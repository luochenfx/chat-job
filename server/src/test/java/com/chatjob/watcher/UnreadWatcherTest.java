package com.chatjob.watcher;

import com.chatjob.platform.Models.ChatMessage;
import com.chatjob.platform.Models.ResumeResult;
import com.chatjob.platform.Models.UnreadThread;
import com.chatjob.platform.Models.WorkLocationResult;
import com.chatjob.platform.ThreadTargetUnsafeException;
import com.chatjob.runlog.RunLog;
import com.chatjob.runlog.RunLogLevel;
import com.chatjob.quality.QualityAssessor;
import com.chatjob.store.ConfigStore;
import com.chatjob.testing.FakePlatformAdapter;
import com.chatjob.time.FixedTimeSource;
import com.chatjob.store.entity.ConversationEntity;
import com.chatjob.store.entity.ReplyLogEntity;
import com.chatjob.store.entity.UnreadTaskEntity;
import com.chatjob.store.mapper.UnreadTaskMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeanUtils;
import org.springframework.lang.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 值守编排（{@code sweepWithTasks}）的单测。
 *
 * <p>这一层之前完全没有测试：{@code UnreadTaskStoreTest} 只管状态机，{@code DigestTest}
 * 只管摘要，两者之间的「先重试还是先扫新」「退避窗口里要不要再点开」「定位不安全该不该
 * 继续重试」全靠读代码确认。而这些恰恰是最容易在后续改动里被悄悄破坏的部分。
 *
 * <p>用 hand-written fake（不引 mock 框架，与项目其余单测一致）。{@code ReplyStore} /
 * {@code ConfigStore} 不是 final，直接继承覆盖 —— 比给五个 mapper 各写一个 fake
 * 少几百行，也不会因为 fake 的 SQL 语义失真而得出错误结论。
 *
 * <p><b>边界</b>：这里验证编排顺序与状态迁移，不验证 Playwright 行为。
 * 后者由 {@code tools/verify-p1.mjs}（真实页面只读）与 {@code tools/verify-p0.mjs} 覆盖。
 */
class UnreadWatcherTest {

    /** 固定时刻：值守链路的时间戳不参与断言，固定住只为去掉一处墙钟依赖 */
    private static final FixedTimeSource TIME = FixedTimeSource.of("2026-03-15T09:00:00");

    private static final String PLATFORM = "boss";

    // ------------------------------------------------------------------ 用例

    @Test
    void 打开态命中面试邀约时不回复只通知并留痕() {
        Fixture f = new Fixture(true);
        f.adapter.messages = List.of(new ChatMessage("mid-1", "周五上午方便来面试吗", false, false));
        f.adapter.unread.add(UnreadThread.of("张三", "张三", "周五上午方便来面试吗", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.adapter.sendCalls).isEmpty();
        assertThat(f.replier.inputs).isEmpty();
        assertThat(f.invite.calls).isEqualTo(1);
        assertThat(f.replyStore.logs).hasSize(1);
        assertThat(f.replyStore.logs.get(0).getAction()).isEqualTo(InterviewInvite.ACTION);
        assertThat(f.mapper.rows.get(0).getStatus()).isEqualTo(UnreadTaskStore.Status.DONE.name());
        assertThat(f.mapper.rows.get(0).getLastAction()).isEqualTo(InterviewInvite.ACTION);
        assertThat(r.replied()).isZero();
    }

    @Test
    void 关闭态命中面试邀约时不回复只通知并留痕() {
        Fixture f = new Fixture(false);
        f.adapter.messages = List.of(new ChatMessage("mid-1", "周五上午方便来面试吗", false, false));
        f.adapter.unread.add(UnreadThread.of("张三", "张三", "周五上午方便来面试吗", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.adapter.sendCalls).isEmpty();
        assertThat(f.invite.calls).isEqualTo(1);
        assertThat(f.replyStore.logs).hasSize(1);
        assertThat(f.replyStore.logs.get(0).getAction()).isEqualTo(InterviewInvite.ACTION);
        // 关闭态没有任务表，留痕只进 reply_log
        assertThat(f.mapper.rows).isEmpty();
    }

    @Test
    void 演练态命中面试邀约只写日志不落库不通知() {
        Fixture f = new Fixture(true);
        f.adapter.messages = List.of(new ChatMessage("mid-1", "周五上午方便来面试吗", false, false));
        f.adapter.unread.add(UnreadThread.of("张三", "张三", "周五上午方便来面试吗", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, true, f.runLog);

        assertThat(f.adapter.sendCalls).isEmpty();
        assertThat(f.invite.calls).isZero();
        assertThat(f.replyStore.logs).isEmpty();
        assertThat(f.mapper.rows).isEmpty();
        assertThat(f.runLog.messages()).anyMatch(s -> s.contains("本会停手"));
    }

    @Test
    void 关闭态不碰任务表也不落任务() {
        Fixture f = new Fixture(false);
        f.adapter.unread.add(UnreadThread.of("张三", "张三", "你还在看机会吗", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        // 关闭态与改造前逐行一致：读完就发，不建任务
        assertThat(f.mapper.rows).isEmpty();
        assertThat(f.adapter.readCalls).containsExactly("read:张三");
        assertThat(r.threads()).isEqualTo(1);
        // 未命中规则 → 关闭态只是计数，不建任务（UNMATCHED 不落库是既有行为）。
        // 同一条消息在打开态计入 replied，见 打开态未命中只计入回复_不再重复计未命中
        assertThat(r.unmatched()).isEqualTo(1);
    }

    @Test
    void 打开态先落任务再点开会话() {
        Fixture f = new Fixture(true);
        f.adapter.unread.add(UnreadThread.of("张三", "张三", "你好", 2));

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        // 点开之前任务必须已经在库里：点开即清红点，顺序错了这条消息就再也捞不回来
        assertThat(f.adapter.events).containsSubsequence("task→张三", "read:张三");
        assertThat(f.mapper.rows).hasSize(1);
        assertThat(f.mapper.rows.get(0).getPlatformConversationId()).isEqualTo("张三");
    }

    @Test
    void 未命中时由AI生成并发送() {
        Fixture f = new Fixture(true);
        f.replier.reply = AiReplier.Reply.ok("还招的，您这边主要看哪块？", "");
        f.adapter.unread.add(UnreadThread.of("张三", "张三", "这个岗位还招人吗", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.adapter.sendCalls).containsExactly("send:张三:还招的，您这边主要看哪块？");
        UnreadTaskEntity task = f.mapper.rows.get(0);
        assertThat(task.getStatus()).isEqualTo(UnreadTaskStore.Status.DONE.name());
        assertThat(task.getLastAction()).isEqualTo(UnreadTaskStore.Action.REPLIED);
        assertThat(r.replied()).isEqualTo(1);
        // 未命中时不该带参考素材
        assertThat(f.replier.inputs).hasSize(1);
        assertThat(f.replier.inputs.get(0).ruleText()).isNull();
        assertThat(f.replyStore.logs.get(0).getReplySource()).isEqualTo(ReplyLogEntity.SOURCE_AI);
    }

    /**
     * 与 {@link #关闭态不碰任务表也不落任务()} 对照：同一条「未命中规则」的消息，
     * 关闭态计入 {@code unmatched}（没兜底文案可发 = 漏回），打开态计入 {@code replied}。
     *
     * <p>这条断言的价值是它记录了「此处不该改」：{@code sweepWithTasks} 里 {@code unmatched}
     * 从不自增，看起来像漏了，其实是两条路径语义不同。真去补上自增，控制台那句
     * 「已回复 N 个，没匹配到规则 M 个」会把同一批会话算两遍。
     */
    @Test
    void 打开态未命中只计入回复_不再重复计未命中() {
        Fixture f = new Fixture(true);
        f.replier.reply = AiReplier.Reply.ok("还招的，您这边主要看哪块？", "");
        f.adapter.unread.add(UnreadThread.of("张三", "张三", "这个岗位还招人吗", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(r.threads()).isEqualTo(1);
        assertThat(r.replied()).isEqualTo(1);
        assertThat(r.unmatched()).isZero();
    }

    @Test
    void 命中规则时模板降级为参考素材而不是直接发() {
        Fixture f = new Fixture(true);
        f.replyStore.engine = engineWith("简历", "方便发一份简历给您");
        f.replier.reply = AiReplier.Reply.ok("可以的，我整理下就发您", "");
        f.adapter.messages = List.of(new ChatMessage("mid-1", "可以发份简历吗", false, false));
        f.adapter.unread.add(UnreadThread.of("李四", "李四", "可以发份简历吗", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        // 打开态的关键差异：命中规则也不能直接甩模板，否则 40 个会话回的全是同一句
        assertThat(f.adapter.sendCalls).containsExactly("send:李四:可以的，我整理下就发您");
        assertThat(f.replier.inputs.get(0).ruleText()).isEqualTo("方便发一份简历给您");
        assertThat(f.replier.inputs.get(0).ruleName()).isNotNull();
    }

    @Test
    void AI主动不回时记枚举原因并收尾为DONE() {
        Fixture f = new Fixture(true);
        f.replier.reply = AiReplier.Reply.skip("NO_SUBSTANCE", "只有表情");
        f.adapter.messages = List.of(new ChatMessage("mid-1", "[图片]", false, true));
        f.adapter.unread.add(UnreadThread.of("王五", "王五", "[图片]", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        UnreadTaskEntity task = f.mapper.rows.get(0);
        assertThat(task.getStatus()).isEqualTo(UnreadTaskStore.Status.DONE.name());
        assertThat(task.getLastAction()).isEqualTo(UnreadTaskStore.Action.AI_SKIPPED);
        assertThat(task.getLastReasonCode()).isEqualTo("NO_SUBSTANCE");
        // skip 是终态：不发送、不重试
        assertThat(f.adapter.sendCalls).isEmpty();
        assertThat(f.replier.inputs).hasSize(1);
        assertThat(f.replyStore.logs.get(0).getAction()).isEqualTo(UnreadTaskStore.Action.AI_SKIPPED);
        assertThat(f.replyStore.logs.get(0).getReasonCode()).isEqualTo("NO_SUBSTANCE");
        assertThat(r.replied()).isZero();
    }

    @Test
    void AI技术失败且未命中时进重试链() {
        Fixture f = new Fixture(true);
        f.replier.reply = AiReplier.Reply.fail("ReadTimeoutException: request timed out");
        f.adapter.unread.add(UnreadThread.of("张三", "张三", "这个岗位还招人吗", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        UnreadTaskEntity task = f.mapper.rows.get(0);
        assertThat(task.getStatus()).isEqualTo(UnreadTaskStore.Status.FAILED.name());
        assertThat(task.getLastAction()).isEqualTo(UnreadTaskStore.Action.AI_FAILED);
        assertThat(task.getNextRetryAt()).isNotNull();
        assertThat(f.adapter.sendCalls).isEmpty();
        assertThat(r.failed()).isEqualTo(1);
    }

    @Test
    void AI技术失败但命中规则时降级用模板() {
        Fixture f = new Fixture(true);
        f.replyStore.engine = engineWith("简历", "方便发一份简历给您");
        f.replier.reply = AiReplier.Reply.fail("HTTP 500");
        f.adapter.messages = List.of(new ChatMessage("mid-1", "可以发份简历吗", false, false));
        f.adapter.unread.add(UnreadThread.of("李四", "李四", "可以发份简历吗", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        // 模板是人工审核过的，AI 挂了也不能比改造前更差
        assertThat(f.adapter.sendCalls).containsExactly("send:李四:方便发一份简历给您");
        assertThat(f.mapper.rows.get(0).getStatus()).isEqualTo(UnreadTaskStore.Status.DONE.name());
        assertThat(f.replyStore.logs.get(0).getReplySource()).isEqualTo(ReplyLogEntity.SOURCE_TEMPLATE);
        assertThat(r.replied()).isEqualTo(1);
    }

    @Test
    void 出站校验拦截时整条不发且不重试() {
        Fixture f = new Fixture(true);
        f.replier.reply = AiReplier.Reply.ok("可以加我微信 13800138000 详聊", "");
        f.adapter.unread.add(UnreadThread.of("张三", "张三", "方便聊聊吗", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.adapter.sendCalls).isEmpty();
        UnreadTaskEntity task = f.mapper.rows.get(0);
        assertThat(task.getStatus()).isEqualTo(UnreadTaskStore.Status.DONE.name());
        assertThat(task.getLastAction()).isEqualTo("BLOCKED_CONTACT");
        // 四检是确定性规则，重试只会再拦一次 —— 不能消耗重试预算
        assertThat(task.getAttemptCount()).isZero();
    }

    @Test
    void 单轮AI调用次数用完后退回待办而不是判失败() {
        Fixture f = new Fixture(true);
        f.config.maxPerSweep = 1;
        f.adapter.unread.add(UnreadThread.of("张三", "张三", "第一个问题", 1));
        f.adapter.unread.add(UnreadThread.of("李四", "李四", "第二个问题", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.replier.inputs).hasSize(1);
        UnreadTaskEntity second = f.mapper.rows.stream()
                .filter(t -> "李四".equals(t.getPlatformConversationId()))
                .findFirst().orElseThrow();
        // 超预算是「下一轮再说」，不是「这条失败了」：用 FAILED 表示会让它 3 轮后被 GAVE_UP
        assertThat(second.getStatus()).isEqualTo(UnreadTaskStore.Status.PENDING.name());
        assertThat(second.getAttemptCount()).isZero();
    }

    @Test
    void 发送未确认送达按失败重试而不是标记完成() {
        Fixture f = new Fixture(true);
        f.replyStore.engine = engineWith("简历", "方便发一份简历给您");
        f.adapter.sendOk = false;
        f.adapter.messages = List.of(new ChatMessage("mid-1", "可以发份简历吗", false, false));
        f.adapter.unread.add(UnreadThread.of("李四", "李四", "可以发份简历吗", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        UnreadTaskEntity task = f.mapper.rows.get(0);
        assertThat(task.getStatus()).isEqualTo(UnreadTaskStore.Status.FAILED.name());
        assertThat(task.getLastAction()).isEqualTo(UnreadTaskStore.Action.SEND_FAILED);
    }

    @Test
    void 定位不安全直接放弃不再重试() {
        Fixture f = new Fixture(true);
        f.adapter.throwOnRead = new ThreadTargetUnsafeException(
                ThreadTargetUnsafeException.AMBIGUOUS_TITLE, "列表里有 2 个同名会话");
        f.adapter.unread.add(UnreadThread.of("张三", "张三", "你好", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        UnreadTaskEntity task = f.mapper.rows.get(0);
        // 同名/摘要变了是确定性失败，重试一万次也不会变好 —— 必须 GAVE_UP 而不是排重试
        assertThat(task.getStatus()).isEqualTo(UnreadTaskStore.Status.GAVE_UP.name());
        assertThat(task.getLastReasonCode()).isEqualTo(ThreadTargetUnsafeException.AMBIGUOUS_TITLE);
        assertThat(task.getNextRetryAt()).isNull();
        // 放弃不算「本轮失败」，它是已定性的结论
        assertThat(r.failed()).isZero();
    }

    @Test
    void 退避窗口内的任务本轮不再点开() {
        Fixture f = new Fixture(true);
        // 先让它失败一次，才有「退避窗口」可谈
        f.replier.reply = AiReplier.Reply.fail("HTTP 500");
        f.adapter.unread.add(UnreadThread.of("张三", "张三", "你好", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);   // 第一次：落任务 → 失败 → 排重试
        assertThat(f.mapper.rows.get(0).getStatus()).isEqualTo(UnreadTaskStore.Status.FAILED.name());

        f.adapter.events.clear();
        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);   // 第二次：还在 1 分钟退避窗口内

        // 红点已清，列表里本来就不该再出现；但即使出现，也不能立刻再点开 ——
        // 否则 3 分钟一轮的扫描会把「退避」退化成「一直重试」
        assertThat(f.adapter.events).doesNotContain("read:张三");
        assertThat(f.mapper.rows).hasSize(1);
        assertThat(f.mapper.rows.get(0).getAttemptCount()).isEqualTo(1);
    }

    @Test
    void 先重试到期任务再扫新未读() {
        Fixture f = new Fixture(true);
        // 造一条已在退避、且已到期的任务
        UnreadTaskEntity old = f.taskStore.openOrTouch(PLATFORM, "甲", f.replyStore.upsert(PLATFORM, "甲"), 1, "dig");
        f.taskStore.markFailed(old, UnreadTaskStore.Action.READ_FAILED, null, "读不到");
        f.mapper.row("甲").setNextRetryAt("2000-01-01T00:00:00");

        f.adapter.unread.add(UnreadThread.of("乙", "乙", "你好", 1));
        f.adapter.unread.add(UnreadThread.of("丙", "丙", "你好", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        List<String> reads = f.adapter.events.stream().filter(e -> e.startsWith("read:")).toList();
        // 顺序不能反：先扫新的话，一个失败的会话要等下一轮才可能被重试，而下一轮可能不会来
        assertThat(reads).containsExactly("read:甲", "read:乙", "read:丙");
        assertThat(r.retried()).isEqualTo(1);
    }

    @Test
    void 重试时带上摘要快照供二次校验() {
        Fixture f = new Fixture(true);
        f.taskStore.openOrTouch(PLATFORM, "甲", f.replyStore.upsert(PLATFORM, "甲"), 1, "digest-abc");
        f.mapper.row("甲").setStatus(UnreadTaskStore.Status.FAILED.name());
        f.mapper.row("甲").setAttemptCount(1);
        f.mapper.row("甲").setMaxAttempts(3);
        f.mapper.row("甲").setNextRetryAt("2000-01-01T00:00:00");

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        // 重试路径只拿得到「会话 id + 摘要」，标题退化为会话 id；
        // 摘要必须原样带过去，否则 3.4 的二次校验形同虚设（重试会发给换了人的会话）
        assertThat(f.adapter.digests).containsExactly("digest-abc");
        assertThat(f.adapter.readTitles).containsExactly("甲");
    }

    @Test
    void 读不到未读数时不落任务也不当成没有未读() {
        Fixture f = new Fixture(true);
        f.adapter.unread.add(UnreadThread.of("张三", "张三", "你好", -1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        // -1 是「读不到」，不是「没有未读」：既不能落任务，也不能静默当 0
        assertThat(f.mapper.rows).isEmpty();
        assertThat(f.adapter.readCalls).isEmpty();
        assertThat(r.threads()).isEqualTo(1);
    }

    @Test
    void 消息区为空按读失败重试() {
        Fixture f = new Fixture(true);
        f.adapter.emptyMessages = true;
        f.adapter.unread.add(UnreadThread.of("张三", "张三", "你好", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.mapper.rows.get(0).getStatus()).isEqualTo(UnreadTaskStore.Status.FAILED.name());
        assertThat(f.mapper.rows.get(0).getLastAction()).isEqualTo(UnreadTaskStore.Action.READ_FAILED);
    }

    @Test
    void 最后一条是自己发的按跳过收尾不重复回复() {
        Fixture f = new Fixture(true);
        f.adapter.messages = List.of(new ChatMessage("mid-2", "方便发一份简历给您", true, false));
        f.adapter.unread.add(UnreadThread.of("张三", "张三", "你好", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.mapper.rows.get(0).getStatus()).isEqualTo(UnreadTaskStore.Status.DONE.name());
        assertThat(f.mapper.rows.get(0).getLastAction()).isEqualTo(ReplyRuleEngine.Action.SKIP_SELF.name());
        assertThat(f.adapter.sendCalls).isEmpty();
    }

    // ------------------------------------------------------------------ 平台系统消息

    /**
     * 2026-11-06 真实事故的完整复现：一次索要之后，平台播报「对方已同意，您的附件简历
     * 已发送给对方」。这条回执含「简历」，被当成 HR 的新消息又触发了一次发简历。
     */
    @Test
    void 最后一条是平台系统消息时既不回复也不发简历() {
        Fixture f = new Fixture(true);
        f.replyStore.engine = resumeEngine("简历", "好的，我把整理好的版本发您");
        f.adapter.messages = List.of(
                new ChatMessage("mid-1", "简历发我一份", false, false),
                new ChatMessage("mid-2", "对方已同意，您的附件简历已发送给对方", false, false, true));
        f.adapter.unread.add(UnreadThread.of("李四", "李四", "对方已同意，您的附件简历已发送给对方", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.adapter.resumeCalls).isEmpty();
        assertThat(f.adapter.sendCalls).isEmpty();
        // 连 AI 都不该问：问了它就有机会把「回执」当成对方又提了一次要求
        assertThat(f.replier.inputs).isEmpty();
        assertThat(r.replied()).isZero();
        UnreadTaskEntity task = f.mapper.rows.get(0);
        // 收尾而不是重试：下一轮读到的还是这条回执
        assertThat(task.getStatus()).isEqualTo(UnreadTaskStore.Status.DONE.name());
        assertThat(task.getLastAction()).isEqualTo(ReplyRuleEngine.Action.SKIP_SYSTEM.name());
        assertThat(f.runLog.messages()).anyMatch(m -> m.contains("系统消息") && m.contains("李四"));
    }

    @Test
    void 关闭态同样不因系统回执再发一次简历() {
        Fixture f = new Fixture(false);
        f.replyStore.engine = resumeEngine("简历", "好的，我把整理好的版本发您");
        f.adapter.messages = List.of(new ChatMessage(
                "mid-2", "对方已查看了您的附件简历", false, false, true));
        f.adapter.unread.add(UnreadThread.of("李四", "李四", "对方已查看了您的附件简历", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.adapter.resumeCalls).isEmpty();
        assertThat(f.adapter.sendCalls).isEmpty();
        // 系统消息不进「未命中」也不进「敏感跳过」：它本来就不该在值守的账上出现
        assertThat(r.unmatched()).isZero();
        assertThat(r.sensitive()).isZero();
    }

    // ------------------------------------------------------------------ 演练模式

    /**
     * 这一组用例守的是一个真实事故：演练模式只判了投递，没判值守，
     * 于是「半夜用演练模式验证链路」变成真的给 HR 发消息。
     */
    @Test
    void 演练模式一条也不发且三张表一行不写() {
        // 打开态同样走演练支路：演练与 ai_reply_enabled 无关，开着 AI 回复时更不能发
        Fixture f = new Fixture(true);
        f.replyStore.engine = engineWith("简历", "方便发一份简历给您");
        f.adapter.messages = List.of(new ChatMessage("mid-1", "可以发份简历吗", false, false));
        f.adapter.unread.add(UnreadThread.of("李四", "李四", "可以发份简历吗", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, true, f.runLog);

        // 1) 不发消息 —— 本用例存在的全部理由
        assertThat(f.adapter.sendCalls).isEmpty();
        // 2) 不写 reply_log：wasProcessed 查的就是它，写进去会让真实运行把这条消息判成重复，永久不回
        assertThat(f.replyStore.logs).isEmpty();
        // 3) 不写冷却时间戳：否则真实运行的前 3 分钟会被自己演练时留下的痕迹挡住
        assertThat(f.replyStore.byId.values())
                .allSatisfy(c -> assertThat(c.getLastOwnReplyAt()).isNull());
        // 4) 不落任务、也不建会话：任务表是真实路径的补偿机制，演练建了却不收尾只会污染它
        assertThat(f.mapper.rows).isEmpty();
        assertThat(f.replyStore.byKey).isEmpty();
        // 5) replied 恒为 0，「本会回复」单独计数 —— 控制台不能把演练说成已回复
        assertThat(r.replied()).isZero();
        assertThat(r.wouldReply()).isEqualTo(1);
        // 流程本身仍然走完：会话确实被点开读了消息区
        assertThat(f.adapter.readCalls).containsExactly("read:李四");
    }

    @Test
    void 关闭态演练同样不发消息() {
        Fixture f = new Fixture(false);
        f.replyStore.engine = engineWith("简历", "方便发一份简历给您");
        f.adapter.messages = List.of(new ChatMessage("mid-1", "可以发份简历吗", false, false));
        f.adapter.unread.add(UnreadThread.of("李四", "李四", "可以发份简历吗", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, true, f.runLog);

        assertThat(f.adapter.sendCalls).isEmpty();
        assertThat(f.mapper.rows).isEmpty();
        assertThat(f.replyStore.logs).isEmpty();
        assertThat(r.wouldReply()).isEqualTo(1);
    }

    @Test
    void 演练模式未命中只计数不排重试() {
        Fixture f = new Fixture(true);
        // P3 起演练也会问 AI（这是唯一能安全看到 AI 输出的地方），所以这里给一个
        // 「AI 主动不回」的结果，验证它同样不计数、不发消息
        f.replier.reply = AiReplier.Reply.skip("NO_SUBSTANCE", "只是寒暄");
        f.adapter.unread.add(UnreadThread.of("张三", "张三", "这个岗位还招人吗", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, true, f.runLog);

        // 真实路径这里会落一条 AI_FAILED 任务并排入重试；演练碰任务表就会留下一条
        // 永远等不到真实运行来收尾的僵尸任务
        assertThat(f.mapper.rows).isEmpty();
        assertThat(r.unmatched()).isEqualTo(1);
        assertThat(r.wouldReply()).isZero();
        assertThat(f.adapter.sendCalls).isEmpty();
    }

    @Test
    void 演练模式不因历史回复记录而误判重复或冷却() {
        Fixture f = new Fixture(true);
        f.replyStore.engine = engineWith("简历", "方便发一份简历给您");
        f.adapter.messages = List.of(new ChatMessage("mid-1", "可以发份简历吗", false, false));
        f.adapter.unread.add(UnreadThread.of("李四", "李四", "可以发份简历吗", 1));
        // 造一条「真实运行已经回过这条消息」的痕迹
        Long conversationId = f.replyStore.upsert(PLATFORM, "李四");
        f.replyStore.processed.add(conversationId + ":mid-1");

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, true, f.runLog);

        // 演练要看的是「规则会怎么判」，不是「库里的旧痕迹怎么拦」——
        // 否则一条已经真实回过的会话在演练里永远显示「未命中」，掩盖规则本身的问题
        assertThat(r.wouldReply()).isEqualTo(1);
        assertThat(f.adapter.sendCalls).isEmpty();
    }

    // ------------------------------------------------------------------ 发简历

    private static ReplyRuleEngine resumeEngine(String keyword, String fallback) {
        return new ReplyRuleEngine(
                List.of(new ReplyRuleEngine.Rule(1L, "简历索取", List.of(keyword),
                        fallback == null ? List.of() : List.of(fallback), true,
                        ReplyRuleEngine.RULE_ACTION_SEND_RESUME)),
                List.of());
    }

    @Test
    void 命中发简历规则时只发简历_不补文字也不花AI调用() {
        Fixture f = new Fixture(true);
        f.replyStore.engine = resumeEngine("简历", "好的，我把整理好的版本发您");
        f.adapter.messages = List.of(new ChatMessage("mid-1", "简历发我一份", false, false));
        f.adapter.unread.add(UnreadThread.of("李四", "李四", "简历发我一份", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.adapter.resumeCalls).containsExactly("resume:李四");
        // 发完简历什么都不要说：连发两条（卡片 + 一句话）在 HR 眼里很像机器人
        assertThat(f.adapter.sendCalls).isEmpty();
        // 动作是确定性的，没有理由去问模型要不要发 —— 问了它就有能力发给不该发的人
        assertThat(f.replier.inputs).isEmpty();
        assertThat(r.replied()).isEqualTo(1);

        ReplyLogEntity log = f.replyStore.logs.get(0);
        assertThat(log.getAction()).isEqualTo(ReplyLogEntity.ACTION_REPLY_RESUME);
        assertThat(log.getReplySource()).isEqualTo(ReplyLogEntity.SOURCE_RESUME);
        assertThat(log.getReplyText()).isNull();
        // 「为什么这么回」必须留在库里，而不是只在日志里
        assertThat(log.getReasonNote()).contains("发简历").contains("简历索取");
    }

    @Test
    void 简历按钮不可用时降级成兜底文案且留痕说明原因() {
        Fixture f = new Fixture(true);
        f.replyStore.engine = resumeEngine("简历", "好的，我把整理好的版本发您");
        f.adapter.resumeResult = ResumeResult.unavailable("求简历：双方回复后可用");
        f.adapter.messages = List.of(new ChatMessage("mid-1", "简历发我一份", false, false));
        f.adapter.unread.add(UnreadThread.of("李四", "李四", "简历发我一份", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.adapter.sendCalls).containsExactly("send:李四:好的，我把整理好的版本发您");
        assertThat(r.replied()).isEqualTo(1);
        ReplyLogEntity log = f.replyStore.logs.get(0);
        assertThat(log.getReasonCode()).isEqualTo("RESUME_UNAVAILABLE");
        assertThat(log.getReasonNote()).contains("按钮不可用");
    }

    @Test
    void 按钮不可用且没有兜底文案时不算失败也不刷屏() {
        Fixture f = new Fixture(true);
        f.replyStore.engine = resumeEngine("简历", null);
        f.adapter.resumeResult = ResumeResult.unavailable("求简历：双方回复后可用");
        f.adapter.messages = List.of(new ChatMessage("mid-1", "简历发我一份", false, false));
        f.adapter.unread.add(UnreadThread.of("李四", "李四", "简历发我一份", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        // 灰按钮重试一万次还是灰的，不能进重试链
        assertThat(f.adapter.sendCalls).isEmpty();
        assertThat(f.mapper.rows.get(0).getStatus()).isEqualTo(UnreadTaskStore.Status.DONE.name());
        assertThat(f.mapper.rows.get(0).getLastAction()).isEqualTo(UnreadTaskStore.Action.AI_SKIPPED);
    }

    @Test
    void 发简历失败进重试链() {
        Fixture f = new Fixture(true);
        f.replyStore.engine = resumeEngine("简历", "好的，我把整理好的版本发您");
        f.adapter.resumeResult = ResumeResult.failed("已点「发简历」但 20 秒内没等到简历卡片");
        f.adapter.messages = List.of(new ChatMessage("mid-1", "简历发我一份", false, false));
        f.adapter.unread.add(UnreadThread.of("李四", "李四", "简历发我一份", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        UnreadTaskEntity task = f.mapper.rows.get(0);
        // 失败先置 FAILED 并排好下次重试时间（PENDING 只用于「本轮跳过、没消耗重试」）
        assertThat(task.getStatus()).isEqualTo(UnreadTaskStore.Status.FAILED.name());
        assertThat(task.getAttemptCount()).isEqualTo(1);
        assertThat(task.getNextRetryAt()).isNotNull();
        assertThat(task.getLastAction()).isEqualTo(UnreadTaskStore.Action.SEND_FAILED);
        assertThat(r.failed()).isEqualTo(1);
        // 没发出去就不该谎报「已回复」
        assertThat(r.replied()).isZero();
    }

    @Test
    void 同一会话已经发过简历时不再发第二份() {
        Fixture f = new Fixture(true);
        f.replyStore.engine = resumeEngine("简历", "好的，我把整理好的版本发您");
        f.replyStore.resumeSent = true;
        f.adapter.messages = List.of(new ChatMessage("mid-3", "简历再发我一份吧", false, false));
        f.adapter.unread.add(UnreadThread.of("李四", "李四", "简历再发我一份吧", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        // 一份简历只有一个版本：同一个 HR 收到第二份只会觉得这边是机器人
        assertThat(f.adapter.resumeCalls).isEmpty();
        // 但也不能把会话晾死 —— 有兜底文案就发它，与「按钮不可用」同一套处置
        assertThat(f.adapter.sendCalls).containsExactly("send:李四:好的，我把整理好的版本发您");
        assertThat(r.replied()).isEqualTo(1);
        ReplyLogEntity log = f.replyStore.logs.get(0);
        assertThat(log.getReasonCode()).isEqualTo("RESUME_ALREADY_SENT");
        assertThat(log.getReasonNote()).contains("已发过简历");
        UnreadTaskEntity task = f.mapper.rows.get(0);
        assertThat(task.getStatus()).isEqualTo(UnreadTaskStore.Status.DONE.name());
        assertThat(task.getLastReasonCode()).isEqualTo("RESUME_ALREADY_SENT");
    }

    @Test
    void 已发过简历且没有兜底文案时静默收尾() {
        Fixture f = new Fixture(true);
        f.replyStore.engine = resumeEngine("简历", null);
        f.replyStore.resumeSent = true;
        f.adapter.messages = List.of(new ChatMessage("mid-3", "简历再发我一份吧", false, false));
        f.adapter.unread.add(UnreadThread.of("李四", "李四", "简历再发我一份吧", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.adapter.resumeCalls).isEmpty();
        assertThat(f.adapter.sendCalls).isEmpty();
        assertThat(f.mapper.rows.get(0).getStatus()).isEqualTo(UnreadTaskStore.Status.DONE.name());
        assertThat(f.mapper.rows.get(0).getLastAction()).isEqualTo(UnreadTaskStore.Action.AI_SKIPPED);
    }

    @Test
    void 演练模式会说要发简历但不真发() {
        Fixture f = new Fixture(true);
        f.replyStore.engine = resumeEngine("简历", "好的，我把整理好的版本发您");
        f.adapter.messages = List.of(new ChatMessage("mid-1", "简历发我一份", false, false));
        f.adapter.unread.add(UnreadThread.of("李四", "李四", "简历发我一份", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, true, f.runLog);

        assertThat(r.wouldReply()).isEqualTo(1);
        assertThat(f.adapter.resumeCalls).isEmpty();
        assertThat(f.adapter.sendCalls).isEmpty();
    }

    // ------------------------------------------------------------------ 日志留痕

    /**
     * 用户报的第一现场是「进回复流程时一条日志都没有，真发了消息的人在日志里找不到自己」。
     *
     * <p>断言的对象是 {@link RunLog} 收到了什么，而不是「代码里有没有写 log」：ADR-0008 之后
     * 值守的日志只从这一个出口出去，它没收到，用户就既看不到文件行、也查不到库里的行。
     * 改造前这里挂的是 logback 的 {@code ListAppender}，因为那时日志只进文件；
     * 现在要钉的是「进库」这条路 —— 而它才是控制台日志面板读的那一份。
     */
    @Test
    void 每个进入回复流程的会话都留下可读日志() {
        Fixture f = new Fixture(true);
        f.replyStore.engine = engineWith("简历", "好的，我把整理好的版本发您");
        f.adapter.messages = List.of(new ChatMessage("mid-1", "方便发一份简历吗", false, false));
        f.adapter.unread.add(UnreadThread.of("李四", "李四", "方便发一份简历吗", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        // 入口：出了问题人第一件事是翻日志，这里必须能看见「谁进了流程」
        assertThat(f.runLog.messages()).anyMatch(m -> m.contains("进入回复流程") && m.contains("李四"));
        // 判定：为什么这么回，必须能直接读出来，不能只落库
        assertThat(f.runLog.messages()).anyMatch(m -> m.contains("判定") && m.contains("李四"));
        // 结果：发出去了还是没发出去，同样要有一行
        assertThat(f.runLog.messages()).anyMatch(m -> m.contains("已发送") && m.contains("李四"));
    }

    /** 跳过的分支也要说清楚跳过了什么 —— 否则「值守跑了但什么都没发生」依然无法归因。 */
    @Test
    void 跳过时把跳过的原因写进任务而不是留空() {
        Fixture f = new Fixture(true);
        f.adapter.messages = List.of(new ChatMessage("mid-1", "你好", true, false));
        f.adapter.unread.add(UnreadThread.of("张三", "张三", "你好", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        UnreadTaskEntity task = f.mapper.rows.get(0);
        assertThat(task.getLastAction()).isEqualTo(ReplyRuleEngine.Action.SKIP_SELF.name());
        // 理由落在 last_error 这个既有字段里（跳过不是错误，但表里没有专门的 note 列，
        // 再为一句说明加一次迁移不划算；人读的话以后统一看 reply_log.reason_note）
        assertThat(task.getLastError()).contains("我方");
    }

    // ------------------------------------------------------------------ 人工接管

    /**
     * 接管后不打开会话：打开会清掉平台上的未读红点，人不在电脑前就会看到「已读没人回」，
     * 比不读更糟（ADR-0016）。但列表页本来就在读的最后一句与未读数要留下来，
     * 否则界面上「接管中」只剩一行标题，用户没有理由回到这个页面。
     */
    @Test
    void 人工接管后不打开会话也不落任务但保留列表摘要() {
        Fixture f = new Fixture(true);
        Long id = f.replyStore.upsert(PLATFORM, "张三");
        f.replyStore.byId.get(id).setAutoReplyPaused(1);
        f.adapter.unread.add(UnreadThread.of("张三", "张三", "在吗，方便聊一下吗", 3));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.adapter.readCalls).isEmpty();
        // 接管期间每一轮都会命中同一条判据，落任务等于留一条注定发不出去的待办
        assertThat(f.mapper.rows).isEmpty();
        assertThat(f.replyStore.lastThreadMessage).isEqualTo("在吗，方便聊一下吗");
        assertThat(f.replyStore.lastThreadUnread).isEqualTo(3);
        assertThat(r.threads()).isEqualTo(1);
        assertThat(r.replied()).isZero();
        assertThat(f.runLog.messages()).anyMatch(m -> m.contains("人工接管") && m.contains("张三"));
    }

    /** 接管在关闭态同样生效：它的含义是「我自己聊」，与系统用什么方式替它说话无关 */
    @Test
    void 关闭态也守人工接管() {
        Fixture f = new Fixture(false);
        Long id = f.replyStore.upsert(PLATFORM, "李四");
        f.replyStore.byId.get(id).setAutoReplyPaused(1);
        f.adapter.unread.add(UnreadThread.of("李四", "李四", "你好", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.adapter.readCalls).isEmpty();
        assertThat(f.adapter.sendCalls).isEmpty();
    }

    /** 判过的质量随轮次带回编排层，由它推 SSE —— 判断层不碰通道 */
    @Test
    void 本轮的质量评估结果随轮次带回() {
        Fixture f = new Fixture(true);
        f.adapter.messages = List.of(new ChatMessage("mid-1", "你好", false, false));
        f.adapter.unread.add(UnreadThread.of("张三", "张三", "你好", 1));
        f.assessor.next = new QualityAssessor.Assessed(1L, PLATFORM, "张三", "Java 工程师",
                "某公司", 88, "条件齐", true);

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(r.assessed()).hasSize(1);
        assertThat(r.assessed().get(0).score()).isEqualTo(88);
        assertThat(r.assessed().get(0).notified()).isTrue();
    }

    // ------------------------------------------------------------------ 装配

    private static ReplyRuleEngine engineWith(String keyword, String reply) {
        return new ReplyRuleEngine(
                List.of(new ReplyRuleEngine.Rule(1L, "简历", List.of(keyword), List.of(reply), true)),
                List.of());
    }

    // ------------------------------------------------------------------ 自动接受工作地点（ADR-0020）

    /** 卡片没有 .text 节点，读消息时拿到的是整块正文：标题、地址与两个按钮字 */
    private static ChatMessage cardMessage(String id) {
        return new ChatMessage(id, "您是否接受此工作地点? 暂不考虑 可以接受", false, false, false, true);
    }

    /** 点过的卡片仍留在消息区，但按钮带 disabled 类，读消息时不再标成「待接受」 */
    private static ChatMessage grayedCardMessage(String id) {
        return new ChatMessage(id, "您是否接受此工作地点? 暂不考虑 可以接受", false, false, false, false);
    }

    @Test
    void 开关没开时连卡片都不去读() {
        Fixture f = new Fixture(false);
        f.adapter.messages = List.of(cardMessage("mid-1"));
        f.adapter.unread.add(UnreadThread.of("王五", "王五", "您是否接受此工作地点?", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.adapter.workLocationCalls).isEmpty();
        assertThat(f.replyStore.logs).extracting(ReplyLogEntity::getAction)
                .doesNotContain(ReplyLogEntity.ACTION_ACCEPT_WORK_LOCATION);
    }

    @Test
    void 卡片是最后一条时点下接受且不再回文字() {
        Fixture f = new Fixture(false);
        f.config.acceptWorkLocation = true;
        f.adapter.workLocationResult =
                WorkLocationResult.accepted("mid-1", true, "「可以接受」已不再可点");
        f.adapter.messages = List.of(cardMessage("mid-1"));
        f.adapter.unread.add(UnreadThread.of("王五", "王五", "您是否接受此工作地点?", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.adapter.workLocationCalls).containsExactly("location:王五");
        assertThat(f.adapter.sendCalls).isEmpty();
        assertThat(f.replyStore.logs).hasSize(1);
        assertThat(f.replyStore.logs.get(0).getAction())
                .isEqualTo(ReplyLogEntity.ACTION_ACCEPT_WORK_LOCATION);
        assertThat(f.replyStore.logs.get(0).getReplySource())
                .isEqualTo(ReplyLogEntity.SOURCE_LOCATION);
        assertThat(r.replied()).isEqualTo(1);
    }

    @Test
    void 卡片后面还有对方消息时照常按那条消息回复() {
        Fixture f = new Fixture(false);
        f.config.acceptWorkLocation = true;
        f.adapter.workLocationResult =
                WorkLocationResult.accepted("mid-1", false, "「可以接受」已不再可点");
        f.replyStore.engine = engineWith("方便吗", "方便的，随时可以");
        f.adapter.messages = List.of(cardMessage("mid-1"),
                new ChatMessage("mid-2", "方便吗", false, false));
        f.adapter.unread.add(UnreadThread.of("王五", "王五", "方便吗", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.adapter.workLocationCalls).containsExactly("location:王五");
        assertThat(f.adapter.sendCalls).containsExactly("send:王五:方便的，随时可以");
    }

    @Test
    void 已接受过的卡片是最后一条时不把卡片文本交给规则() {
        Fixture f = new Fixture(false);
        f.config.acceptWorkLocation = true;
        f.adapter.workLocationResult =
                WorkLocationResult.notClickable("「可以接受」已不可点（此前已接受过），本轮不点", true);
        f.adapter.messages = List.of(grayedCardMessage("mid-1"));
        f.adapter.unread.add(UnreadThread.of("王五", "王五", "您是否接受此工作地点?", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.adapter.sendCalls).isEmpty();
        assertThat(f.replyStore.logs).isEmpty();
        assertThat(f.runLog.messages()).anyMatch(m -> m.contains("此前已接受过"));
        assertThat(f.runLog.messages()).noneMatch(m -> m.contains("接受工作地点未成功"));
    }

    @Test
    void 已接受过的卡片不再挡住对方后续消息_关闭态() {
        Fixture f = new Fixture(false);
        f.config.acceptWorkLocation = true;
        // 平台代发「工作地点我可以接受。」后，卡片不再是最后一条，按钮也带上了 disabled 类。
        // 写死 cardIsLast=true 会让对方这句「方便吗」被整条跳过 —— 2026-11-09 真实点击取证。
        f.adapter.workLocationResult =
                WorkLocationResult.notClickable("「可以接受」已不可点（此前已接受过），本轮不点", false);
        f.replyStore.engine = engineWith("方便吗", "方便的，随时可以");
        f.adapter.messages = List.of(grayedCardMessage("mid-1"),
                new ChatMessage("mid-2", "工作地点我可以接受。", true, false),
                new ChatMessage("mid-3", "方便吗", false, false));
        f.adapter.unread.add(UnreadThread.of("王五", "王五", "方便吗", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.adapter.workLocationCalls).containsExactly("location:王五");
        assertThat(f.adapter.sendCalls).containsExactly("send:王五:方便的，随时可以");
        assertThat(f.runLog.messages()).anyMatch(m -> m.contains("此前已接受过"));
    }

    @Test
    void 已接受过的卡片不再挡住对方后续消息_打开态() {
        Fixture f = new Fixture(true);
        f.config.acceptWorkLocation = true;
        f.adapter.workLocationResult =
                WorkLocationResult.notClickable("「可以接受」已不可点（此前已接受过），本轮不点", false);
        f.replier.reply = AiReplier.Reply.ok("方便的，随时可以", "");
        f.adapter.messages = List.of(grayedCardMessage("mid-1"),
                new ChatMessage("mid-2", "工作地点我可以接受。", true, false),
                new ChatMessage("mid-3", "方便吗", false, false));
        f.adapter.unread.add(UnreadThread.of("王五", "王五", "方便吗", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, false, f.runLog);

        assertThat(f.adapter.sendCalls).containsExactly("send:王五:方便的，随时可以");
        assertThat(f.mapper.rows.get(0).getLastAction())
                .isEqualTo(UnreadTaskStore.Action.REPLIED);
    }

    @Test
    void 按钮已不可点时不该挡住回复_模型判据() {
        // 同一个状态，卡片位置不同，结论必须相反：这是「点过之后对方还能继续聊」的关键
        assertThat(WorkLocationResult.notClickable("已不可点", false).blocksReply()).isFalse();
        assertThat(WorkLocationResult.notClickable("已不可点", true).blocksReply()).isTrue();
        assertThat(WorkLocationResult.accepted("mid-1", true, "已接受").blocksReply()).isTrue();
        assertThat(WorkLocationResult.noCard().blocksReply()).isFalse();
    }

    @Test
    void 演练不会把已接受过的卡片说成还会再点() {
        Fixture f = new Fixture(false);
        f.config.acceptWorkLocation = true;
        // readMessages 现在只把「按钮仍可点」的卡片标出来，点过的卡片标记是 false
        f.adapter.messages = List.of(grayedCardMessage("mid-1"),
                new ChatMessage("mid-2", "工作地点我可以接受。", true, false));
        f.adapter.unread.add(UnreadThread.of("王五", "王五", "工作地点我可以接受。", 1));

        f.watcher.sweep(f.adapter, PLATFORM, false, true, f.runLog);

        assertThat(f.runLog.messages()).noneMatch(m -> m.contains("本会接受工作地点"));
        assertThat(f.adapter.workLocationCalls).isEmpty();
    }

    @Test
    void 演练模式只说本会接受不真的点() {
        Fixture f = new Fixture(false);
        f.config.acceptWorkLocation = true;
        f.adapter.messages = List.of(cardMessage("mid-1"));
        f.adapter.unread.add(UnreadThread.of("王五", "王五", "您是否接受此工作地点?", 1));

        UnreadWatcher.SweepResult r = f.watcher.sweep(f.adapter, PLATFORM, false, true, f.runLog);

        assertThat(f.adapter.workLocationCalls).isEmpty();
        assertThat(f.adapter.sendCalls).isEmpty();
        assertThat(f.replyStore.logs).isEmpty();
        assertThat(r.replied()).isZero();
        assertThat(r.wouldReply()).isEqualTo(1);
        assertThat(f.runLog.messages()).anyMatch(m -> m.contains("本会接受工作地点"));
    }

    /**
     * 把 UnreadWatcher 的四个依赖装起来。
     *
     * <p>「先落任务再点开」这件事必须从**任务表写入**那一刻观测，而不是从建会话观测 ——
     * 所以 fake mapper 的 insert 会把事件打到 adapter 的同一根时间线上，
     * 这样 {@code containsSubsequence} 断言的才是真的顺序。
     */
    private static final class Fixture {
        final FakeMapper mapper = new FakeMapper();
        final FakePlatformAdapter adapter = new FakePlatformAdapter();
        final FakeReplyStore replyStore = new FakeReplyStore(adapter);
        final FakeConfig config;
        final FakeReplier replier = new FakeReplier();
        final FakeAssessor assessor = new FakeAssessor();
        final FakeInvite invite = new FakeInvite();
        final UnreadTaskStore taskStore;
        final UnreadWatcher watcher;
        final RecordingRunLog runLog = new RecordingRunLog();

        Fixture(boolean aiReplyEnabled) {
            this.config = new FakeConfig(aiReplyEnabled);
            this.mapper.events = adapter.events;
            this.taskStore = new UnreadTaskStore(mapper, TIME);
            this.watcher = new UnreadWatcher(replyStore, taskStore, config, replier, assessor, invite);
        }
    }

    // ------------------------------------------------------------------ fakes

    /** 面试邀约通知的假件：只记调用次数，不打网络也不碰数据库（ADR-0021）。 */
    private static class FakeInvite extends InterviewInvite {
        int calls;
        boolean claimed = true;

        FakeInvite() {
            super(null, null, null, null);
        }

        @Override
        public boolean notifyOnce(String platform, String threadTitle, ChatMessage last,
                                  Long conversationId, RunLog runLog) {
            calls++;
            return claimed;
        }
    }

    /** 只覆盖 UnreadWatcher 用到的那几个方法；mapper 传 null 不影响（不会走到）。 */
    private static class FakeConfig extends ConfigStore {
        private final boolean enabled;
        int maxPerSweep = 5;
        String style = "";
        List<String> toneTerms = List.of();
        boolean toneCheck = true;
        /** 默认关，与 V21 的列默认值一致；只有专门测这个动作的用例才打开 */
        boolean acceptWorkLocation = false;

        FakeConfig(boolean enabled) {
            super(null, null, null, null, null, new ObjectMapper(), TIME);
            this.enabled = enabled;
        }

        @Override
        public boolean aiReplyEnabled() {
            return enabled;
        }

        @Override
        public String aiIntroduce() {
            return "";
        }

        @Override
        public String aiReplyStyle() {
            return style;
        }

        @Override
        public int aiReplyMaxPerSweep() {
            return maxPerSweep;
        }

        @Override
        public List<String> toneTerms() {
            return toneTerms;
        }

        @Override
        public boolean toneCheckEnabled() {
            return toneCheck;
        }

        @Override
        public boolean platformWorkLocationAcceptEnabled(String platform) {
            return acceptWorkLocation;
        }
    }

    /**
     * 质量评估的 fake。默认什么都不判 —— 这条链路的单测只关心「有没有被调、调了几次」，
     * 判断本身由 {@code QualityAssessorTest} 与 {@code QualityJudgeTest} 覆盖。
     */
    private static class FakeAssessor extends QualityAssessor {
        QualityAssessor.Assessed next;
        final List<QualityAssessor.Assessed> calls = new ArrayList<>();

        FakeAssessor() {
            super(null, null, null, null, null, null, new ObjectMapper(), TIME);
        }

        @Override
        public Budget budget() {
            return new Budget(10);
        }

        @Override
        public Assessed assessIfDue(ConversationEntity conversation, List<ChatMessage> messages,
                                    Budget budget, RunLog runLog) {
            if (next == null) {
                return null;
            }
            Assessed result = next;
            next = null;
            calls.add(result);
            return result;
        }
    }

    /**
     * AI 生成器的 fake。真实 {@code AiReplier} 要打网络，单测只关心
     * 「拿到什么输入」和「怎么处理它给出的三类结果」。
     */
    private static class FakeReplier extends AiReplier {
        AiReplier.Reply reply = AiReplier.Reply.ok("方便发个简历给您看看吗", "");
        final List<AiReplier.Input> inputs = new ArrayList<>();

        FakeReplier() {
            super(null, null, null, new ObjectMapper());
        }

        @Override
        public Reply reply(Input input) {
            inputs.add(input);
            return reply;
        }
    }

    private static class FakeReplyStore extends ReplyStore {
        ReplyRuleEngine engine = ReplyRuleEngine.empty();
        final Map<String, ConversationEntity> byKey = new HashMap<>();
        final Map<Long, ConversationEntity> byId = new HashMap<>();
        final Set<String> processed = new HashSet<>();
        final List<ReplyLogEntity> logs = new ArrayList<>();
        /** 「这个会话已经发过简历」的伪造状态：真实判据查 reply_log，这里只关心它被读到了 */
        boolean resumeSent;
        private long seq = 0;

        FakeReplyStore(FakePlatformAdapter adapter) {
            super(null, null, null, null, null, TIME);
        }

        @Override
        public ReplyRuleEngine engine() {
            return engine;
        }

        @Override
        public ConversationEntity upsertConversation(String platform, String key, Long jobPostingId) {
            ConversationEntity c = byKey.get(key);
            if (c == null) {
                c = new ConversationEntity();
                c.setId(++seq);
                c.setPlatform(platform);
                c.setPlatformConversationId(key);
                byKey.put(key, c);
                byId.put(c.getId(), c);
            }
            return c;
        }

        /** 给用例用的便捷入口：先建会话再拿 id */
        Long upsert(String platform, String key) {
            return upsertConversation(platform, key, null).getId();
        }

        @Override
        public ConversationEntity findById(Long conversationId) {
            return conversationId == null ? null : byId.get(conversationId);
        }

        @Override
        public ConversationEntity findConversation(String platform, String conversationKey) {
            return byKey.get(conversationKey);
        }

        @Override
        public boolean wasProcessed(Long conversationId, String messageId) {
            return processed.contains(conversationId + ":" + messageId);
        }

        @Override
        public boolean resumeAlreadySent(Long conversationId) {
            return resumeSent;
        }

        @Override
        public boolean inCooldown(ConversationEntity conversation) {
            return false;
        }

        @Override
        public void markOwnReply(ConversationEntity conversation) {
            conversation.setLastOwnReplyAt(TIME.stamp());
        }

        @Override
        public void recordHrMessage(ConversationEntity conversation) {
            // 效果采集不参与决策，这里不关心
        }

        String lastThreadMessage;
        int lastThreadUnread = -1;

        @Override
        public void recordThreadObservation(ConversationEntity conversation, String lastMessage, int unread) {
            lastThreadMessage = lastMessage;
            lastThreadUnread = unread;
        }

        @Override
        public void log(ReplyLogEntity entity) {
            logs.add(entity);
        }
    }

    /** 与 UnreadTaskStoreTest 同款 fake：返回副本，避免「忘了 update 却以为落库」蒙混过关 */
    private static final class FakeMapper implements UnreadTaskMapper {

        private static final Set<String> OPEN = Set.of("PENDING", "PROCESSING", "FAILED");

        final List<UnreadTaskEntity> rows = new ArrayList<>();
        /** 与 adapter 共用的事件时间线：用来断言「落任务」发生在「点开会话」之前 */
        List<String> events = new ArrayList<>();
        private long seq = 0;

        UnreadTaskEntity row(String key) {
            return rows.stream().filter(r -> key.equals(r.getPlatformConversationId())).findFirst().orElseThrow();
        }

        @Override
        public UnreadTaskEntity findById(Long id) {
            return rows.stream().filter(r -> r.getId().equals(id)).findFirst()
                    .map(UnreadWatcherTest::copy).orElse(null);
        }

        @Override
        public UnreadTaskEntity findOpen(String platform, String key) {
            return rows.stream()
                    .filter(r -> platform.equals(r.getPlatform()) && key.equals(r.getPlatformConversationId()))
                    .filter(r -> OPEN.contains(r.getStatus()))
                    .max(Comparator.comparing(UnreadTaskEntity::getId))
                    .map(UnreadWatcherTest::copy).orElse(null);
        }

        @Override
        public List<UnreadTaskEntity> findDueForRetry(String now, int limit) {
            return rows.stream()
                    .filter(r -> {
                        // 与 UnreadTaskMapper 的 SQL 对齐：FAILED 按退避到期（时间缺失算到期），
                        // PENDING 只认已排到期的那种（手动重试）
                        if ("FAILED".equals(r.getStatus())) {
                            return r.getAttemptCount() < r.getMaxAttempts()
                                    && (r.getNextRetryAt() == null || r.getNextRetryAt().compareTo(now) <= 0);
                        }
                        return "PENDING".equals(r.getStatus())
                                && r.getNextRetryAt() != null
                                && r.getNextRetryAt().compareTo(now) <= 0;
                    })
                    .sorted(Comparator.comparing(
                            r -> r.getNextRetryAt() == null ? r.getCreatedAt() : r.getNextRetryAt()))
                    .limit(limit)
                    .map(UnreadWatcherTest::copy)
                    .toList();
        }

        @Override
        public int insert(UnreadTaskEntity entity) {
            UnreadTaskEntity row = copy(entity);
            row.setId(++seq);
            rows.add(row);
            entity.setId(row.getId());
            events.add("task→" + entity.getPlatformConversationId());
            return 1;
        }

        @Override
        public int update(UnreadTaskEntity entity) {
            for (int i = 0; i < rows.size(); i++) {
                if (rows.get(i).getId().equals(entity.getId())) {
                    rows.set(i, copy(entity));
                    return 1;
                }
            }
            return 0;
        }
    }

    private static UnreadTaskEntity copy(UnreadTaskEntity source) {
        UnreadTaskEntity target = new UnreadTaskEntity();
        BeanUtils.copyProperties(source, target);
        return target;
    }

    /**
     * 只记录收到的行，不落库。用假的而不是真表：这里验的是「值守到底往外说了什么」，
     * 真表那条路由 {@code RunLogTest} 覆盖（它要验的是级别与两处副本同源）。
     */
    private static final class RecordingRunLog implements RunLog {
        private final List<String> messages = new ArrayList<>();
        private final List<RunLogLevel> levels = new ArrayList<>();

        List<String> messages() {
            return messages;
        }

        List<RunLogLevel> levels() {
            return levels;
        }

        @Override
        public void info(String message) {
            record(RunLogLevel.INFO, message);
        }

        @Override
        public void warn(String message) {
            record(RunLogLevel.WARN, message);
        }

        @Override
        public void error(String message) {
            record(RunLogLevel.ERROR, message);
        }

        @Override
        public void error(String message, Throwable cause) {
            record(RunLogLevel.ERROR, message);
        }

        @Override
        public void warn(String message, Throwable cause) {
            record(RunLogLevel.WARN, message);
        }

        @Override
        public void log(RunLogLevel level, String message) {
            record(level, message);
        }

        private void record(RunLogLevel level, String message) {
            levels.add(level);
            messages.add(message);
        }
    }
}
