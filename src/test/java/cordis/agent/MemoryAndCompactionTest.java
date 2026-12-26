package cordis.agent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Test;

import cordis.core.Context;
import cordis.sqlite.SqlitePlugin;
import cordis.util.Maps;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 记忆与上下文压缩单测：{@link MemoryService}（qa 主干分离、残缺配对自修复、会话列表与清空）、
 * {@link CompactionPolicy}，以及 {@link SessionService} + {@link ContextCompactor} 滚动压缩与失败降级。
 */
public class MemoryAndCompactionTest {

    private Context root;

    @After
    public void tearDown() {
        if (root != null) {
            root.scheduler.shutdown();
        }
    }

    @Test
    public void compactionPolicyDefaultsAndValidation() {
        CompactionPolicy def = CompactionPolicy.defaults();
        assertTrue(def.enabled());
        assertEquals(3, def.keepHeadTurns);
        assertEquals(10, def.keepTailTurns);
        assertEquals(30, def.triggerTurns);
        assertEquals(150_000, def.triggerChars);
        assertFalse(def.shouldTrigger(29, 149_999));
        assertTrue(def.shouldTrigger(30, 100));
        assertTrue(def.shouldTrigger(1, 150_000));

        CompactionPolicy disabled = CompactionPolicy.disabled();
        assertFalse(disabled.enabled());
        assertFalse(disabled.shouldTrigger(999, 9_999_999));

        try {
            new CompactionPolicy(-1, 10, 30, 150_000);
            fail("expected negative parameter rejection");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("keepHeadTurns"));
        }
    }

    @Test
    public void memoryQaSeparationTailRepairAndClear() {
        root = Context.root();
        root.registry.use(SqlitePlugin.INSTANCE, Maps.of("url", "jdbc:sqlite::memory:"))
                .await().join();
        root.registry.use(MemoryPlugin.INSTANCE, Maps.of()).await().join();
        MemoryService memory = root.get("memory");

        AtomicInteger repairedCount = new AtomicInteger();
        root.on(MemoryService.EVT_REPAIRED, args -> {
            repairedCount.set((Integer) args[1]);
            return null;
        });

        // 写入一轮完整对话（含工具过程）+ 一条悬空的 assistant(tool_calls)
        List<LlmMessage> batch = Arrays.asList(
                LlmMessage.user("第一问"),
                LlmMessage.assistant(LlmReply.toolCall("c1", "read_file", "{\"path\":\"a.txt\"}")),
                LlmMessage.toolResult("c1", "{\"lines\":[\"raw\"]}"),
                LlmMessage.assistant(LlmReply.answer("第一答")),
                LlmMessage.assistant(LlmReply.toolCall("c_dangling", "read_file", "{}")));
        memory.appendAllSync("s1", batch);

        // loadSync 修复尾部悬空调用并保留 4 条完整记录
        List<LlmMessage> full = memory.loadSync("s1");
        root.scheduler.awaitIdle();
        assertEquals(4, full.size());
        assertEquals(1, repairedCount.get());

        // loadQaSync 只返回问答主干（2 条）
        List<LlmMessage> qa = memory.loadQaSync("s1");
        assertEquals(2, qa.size());
        assertEquals("第一问", qa.get(0).content);
        assertEquals("第一答", qa.get(1).content);

        // sessionsSync 与 deleteSync
        List<SessionInfo> sessions = memory.sessionsSync();
        assertEquals(1, sessions.size());
        assertEquals("s1", sessions.get(0).id);
        assertEquals("第一问", sessions.get(0).title);

        memory.deleteSync("s1");
        assertTrue(memory.loadSync("s1").isEmpty());
        assertTrue(memory.sessionsSync().isEmpty());
    }

    @Test
    public void sessionRollingCompactionNonDestructiveAndGracefulFallback() {
        final AtomicBoolean failSummarizer = new AtomicBoolean(false);
        final List<String> summaryInputs = new ArrayList<String>();
        final List<List<String>> seenUsers = new ArrayList<List<String>>();

        LlmClient llm = (history, tools, system) -> {
            if (system != null && system.contains("对话历史压缩助手")) {
                if (failSummarizer.get()) {
                    throw new IllegalStateException("summarizer down");
                }
                summaryInputs.add(history.get(0).content);
                return LlmReply.answer("摘要#" + summaryInputs.size());
            }
            List<String> users = new ArrayList<String>();
            for (LlmMessage m : history) {
                if ("user".equals(m.role)) {
                    users.add(m.content);
                }
            }
            seenUsers.add(users);
            return LlmReply.answer("答：" + history.get(history.size() - 1).content);
        };

        root = Context.root();
        root.registry.use(SqlitePlugin.INSTANCE, Maps.of("url", "jdbc:sqlite::memory:"))
                .await().join();
        root.registry.use(MemoryPlugin.INSTANCE, Maps.of()).await().join();
        root.registry.use(AgentPlugin.INSTANCE, Maps.of("llm", llm, "maxSteps", 4)).await().join();
        // 保前 1 轮 + 最近 2 轮，满 4 轮触发压缩
        root.registry.use(SessionPlugin.INSTANCE, Maps.of(
                "compaction", new CompactionPolicy(1, 2, 4, 0))).await().join();

        SessionService sessions = root.get("sessions");
        MemoryService memory = root.get("memory");

        // 第 1..4 轮：均未达触发点（第 4 轮进入前库里只有 3 轮）
        for (int i = 1; i <= 4; i++) {
            sessions.send("chat-1", "Q" + i).completion().join();
        }
        assertTrue(summaryInputs.isEmpty());

        // 第 5 轮进入前库里 4 轮 → 触发首次压缩（摘要 Q2，保留 [Q1, 摘要#1, Q3, Q4, Q5]）
        final List<CompactionResult> events = new ArrayList<CompactionResult>();
        sessions.send("chat-1", "Q5", new AgentListener() {
            @Override
            public void onCompacted(CompactionResult result) {
                events.add(result);
            }
        }).completion().join();

        assertEquals(1, events.size());
        assertEquals(1, summaryInputs.size());
        assertTrue(summaryInputs.get(0).contains("Q2"));
        assertFalse(summaryInputs.get(0).contains("Q1"));
        List<String> fifthUsers = seenUsers.get(seenUsers.size() - 1);
        assertEquals(5, fifthUsers.size());
        assertEquals("Q1", fifthUsers.get(0));
        assertTrue(fifthUsers.get(1).contains("摘要#1"));
        assertEquals("Q3", fifthUsers.get(2));
        assertEquals("Q4", fifthUsers.get(3));
        assertEquals("Q5", fifthUsers.get(4));

        // 原始 QA 历史未被破坏（5 问 + 5 答 = 10 条）
        assertEquals(10, memory.loadQaSync("chat-1").size());

        // 第 6 轮：摘要调用故障时应优雅降级继续对话，而不是把对话打崩
        failSummarizer.set(true);
        AgentResult fallbackResult = sessions.send("chat-1", "Q6").completion().join();
        assertTrue(fallbackResult.completed());
        assertEquals("答：Q6", fallbackResult.answer);
        assertEquals(12, memory.loadQaSync("chat-1").size());
    }

    @Test
    public void sessionSerializesSameSessionAndRunsDifferentSessionsConcurrently() {
        final List<String> sameSessionHistorySizes = Collections.synchronizedList(new ArrayList<String>());
        LlmClient slowLlm = (history, tools, system) -> {
            String msg = history.get(history.size() - 1).content;
            if (msg.startsWith("same-")) {
                sameSessionHistorySizes.add(msg + ":" + history.size());
            }
            Thread.sleep(150);
            return LlmReply.answer("ok:" + msg);
        };

        root = Context.root();
        root.registry.use(SqlitePlugin.INSTANCE, Maps.of("url", "jdbc:sqlite::memory:"))
                .await().join();
        root.registry.use(MemoryPlugin.INSTANCE, Maps.of()).await().join();
        root.registry.use(AgentPlugin.INSTANCE, Maps.of("llm", slowLlm, "maxSteps", 2)).await().join();
        root.registry.use(SessionPlugin.INSTANCE, Maps.of()).await().join();
        SessionService sessions = root.get("sessions");

        // 不同会话应真正并发：两个各 150ms 的请求总耗时应明显小于 280ms
        long start = System.currentTimeMillis();
        AgentCall cA = sessions.send("sess-A", "hi-A");
        AgentCall cB = sessions.send("sess-B", "hi-B");
        assertEquals("ok:hi-A", cA.completion().join().answer);
        assertEquals("ok:hi-B", cB.completion().join().answer);
        long concurrentElapsed = System.currentTimeMillis() - start;
        assertTrue("expected concurrent execution, elapsed=" + concurrentElapsed + "ms",
                concurrentElapsed < 280);

        // 同一会话的两轮必须串行：第二轮一定能看见第一轮落库后的历史（size=3 而非 1）
        AgentCall s1 = sessions.send("sess-same", "same-1");
        AgentCall s2 = sessions.send("sess-same", "same-2");
        s1.completion().join();
        s2.completion().join();
        assertEquals(2, sameSessionHistorySizes.size());
        assertTrue(sameSessionHistorySizes.contains("same-1:1")
                || sameSessionHistorySizes.contains("same-2:1"));
        assertTrue(sameSessionHistorySizes.contains("same-1:3")
                || sameSessionHistorySizes.contains("same-2:3"));
    }

}
