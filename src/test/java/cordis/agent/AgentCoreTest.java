package cordis.agent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.After;
import org.junit.Test;

import cordis.core.Context;
import cordis.core.Disposable;
import cordis.util.Maps;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@code cordis.agent} 编排核心单测：{@link ToolCallAggregator}、{@link ToolCallCodec}、
 * {@link ToolError}、{@link ToolService} 热插拔，以及 {@link AgentService} 多轮循环、
 * 工具并发有序回填、流式 delta、异常回填、打满强制收尾与取消。
 */
public class AgentCoreTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private Context root;

    @After
    public void tearDown() {
        if (root != null) {
            root.scheduler.shutdown();
        }
    }

    @Test
    public void toolCallAggregatorAssemblesInterleavedSlotsAndFailsFast() {
        ToolCallAggregator agg = new ToolCallAggregator();
        agg.add(new ToolCallDelta(1, "c2", "clock", "{"));
        agg.add(new ToolCallDelta(0, "c1", "math", "{\"a\":"));
        agg.add(new ToolCallDelta(1, null, null, "}"));
        agg.add(new ToolCallDelta(0, null, null, "6}"));

        List<ToolCall> calls = agg.complete();
        assertEquals(2, calls.size());
        assertEquals("c1", calls.get(0).id);
        assertEquals("math", calls.get(0).name);
        assertEquals("{\"a\":6}", calls.get(0).arguments);
        assertEquals("c2", calls.get(1).id);
        assertEquals("clock", calls.get(1).name);
        assertEquals("{}", calls.get(1).arguments);

        // 缺少 name 的截断流必须 fail-fast
        ToolCallAggregator broken = new ToolCallAggregator();
        broken.add(new ToolCallDelta(0, "c1", null, "{\"x\":1}"));
        try {
            broken.complete();
            fail("expected incomplete tool call failure");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("incomplete"));
        }
    }

    @Test
    public void toolCallCodecRoundTripsSpecialCharacters() {
        assertNull(ToolCallCodec.encode(Collections.<ToolCall>emptyList()));
        assertTrue(ToolCallCodec.decode(null).isEmpty());

        List<ToolCall> original = Arrays.asList(
                new ToolCall("id\t1", "write_file", "{\"text\":\"a\\nb\\tc\\\\d\"}"),
                new ToolCall("id_2", "grep", "{\"pattern\":\"line1\nline2\r\"}"));
        String encoded = ToolCallCodec.encode(original);
        List<ToolCall> decoded = ToolCallCodec.decode(encoded);

        assertEquals(2, decoded.size());
        assertEquals(original.get(0).id, decoded.get(0).id);
        assertEquals(original.get(0).name, decoded.get(0).name);
        assertEquals(original.get(0).arguments, decoded.get(0).arguments);
        assertEquals(original.get(1).arguments, decoded.get(1).arguments);
    }

    @Test
    public void toolErrorProducesValidEscapedJson() throws Exception {
        String raw = ToolError.of("bad \"quote\"\nline2\t\\slash");
        JsonNode node = JSON.readTree(raw);
        assertEquals("bad \"quote\"\nline2\t\\slash", node.path("error").asText());

        JsonNode nullNode = JSON.readTree(ToolError.of(null));
        assertTrue(nullNode.path("error").isNull());
    }

    @Test
    public void toolServiceSnapshotSortingDuplicateGuardAndHotUnplug() {
        root = Context.root();
        root.registry.use(AgentPlugin.INSTANCE, Maps.of(
                "llm", (LlmClient) (h, t, s) -> LlmReply.answer("ok"))).await().join();
        ToolService tools = root.get("agent.tools");

        Disposable regB = tools.add(stubTool("zeta", args -> "{}"));
        Disposable regA = tools.add(stubTool("alpha", args -> "{}"));
        List<Tool> snap = tools.snapshot();
        assertEquals(2, snap.size());
        assertEquals("alpha", snap.get(0).name());
        assertEquals("zeta", snap.get(1).name());

        // 同名注册直接报错
        try {
            tools.add(stubTool("alpha", args -> "{}"));
            fail("expected duplicate tool rejection");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("alpha"));
        }

        // dispose 即热卸载
        regA.dispose();
        List<Tool> after = tools.snapshot();
        assertEquals(1, after.size());
        assertEquals("zeta", after.get(0).name());
        regB.dispose();
    }

    @Test
    public void agentLoopConcurrentToolsOrderBackfillDeltasAndErrorRecovery() {
        final AtomicInteger round = new AtomicInteger();
        LlmClient llm = new LlmClient() {
            @Override
            public LlmReply chat(List<LlmMessage> history, List<Tool> tools, String system) {
                return chat(history, tools, system, null);
            }

            @Override
            public LlmReply chat(List<LlmMessage> history, List<Tool> tools, String system,
                                 Consumer<String> onDelta) {
                int step = round.incrementAndGet();
                if (step == 1) {
                    // 同时请求 3 个工具：慢工具在先、快工具在后 + 1 个不存在的工具
                    return LlmReply.withToolCalls(Arrays.asList(
                            new ToolCall("c1", "slow", "{}"),
                            new ToolCall("c2", "boom", "{}"),
                            new ToolCall("c3", "ghost", "{}")));
                }
                if (onDelta != null) {
                    onDelta.accept("最终");
                    onDelta.accept("答案");
                }
                return LlmReply.answer("最终答案");
            }
        };

        root = Context.root();
        root.registry.use(AgentPlugin.INSTANCE, Maps.of("llm", llm, "maxSteps", 5)).await().join();
        ToolService tools = root.get("agent.tools");
        tools.add(stubTool("slow", args -> {
            Thread.sleep(60);
            return "{\"v\":\"slow-ok\"}";
        }));
        tools.add(stubTool("boom", args -> {
            throw new IllegalStateException("tool \"exploded\"");
        }));

        AgentService agent = root.get("agent");
        List<LlmMessage> history = new ArrayList<LlmMessage>();
        final List<String> deltas = new ArrayList<String>();
        AgentResult result = agent.run(history, "go", new AgentListener() {
            @Override
            public void onDelta(String text) {
                deltas.add(text);
            }
        }).completion().join();

        assertTrue(result.completed());
        assertEquals("最终答案", result.answer);
        assertEquals(2, result.steps);
        assertEquals(3, result.toolCalls);
        assertEquals(Arrays.asList("最终", "答案"), deltas);

        // 历史里三条 tool 消息严格按请求顺序 c1 → c2 → c3 回填
        assertEquals("c1", history.get(2).toolCallId);
        assertEquals("{\"v\":\"slow-ok\"}", history.get(2).content);
        assertEquals("c2", history.get(3).toolCallId);
        assertTrue(history.get(3).content.contains("\"error\":"));
        assertTrue(history.get(3).content.contains("exploded"));
        assertEquals("c3", history.get(4).toolCallId);
        assertTrue(history.get(4).content.contains("unknown tool"));
    }

    @Test
    public void agentLoopMaxStepsForcedSummaryAndCancellation() {
        // 1) 打满 maxSteps 触发无工具强制收尾
        LlmClient endless = (history, tools, system) -> {
            if (tools.isEmpty()) {
                return LlmReply.answer("已按已有结果收尾总结");
            }
            return LlmReply.toolCall("c_" + history.size(), "echo", "{}");
        };
        root = Context.root();
        root.registry.use(AgentPlugin.INSTANCE, Maps.of("llm", endless, "maxSteps", 2))
                .await().join();
        ((ToolService) root.get("agent.tools")).add(stubTool("echo", args -> "{\"ok\":true}"));

        AgentService agent = root.get("agent");
        AgentResult maxResult = agent.run(new ArrayList<LlmMessage>(), "loop forever")
                .completion().join();
        assertEquals(AgentResult.StopReason.MAX_STEPS, maxResult.stopReason);
        assertFalse(maxResult.completed());
        assertEquals(2, maxResult.steps);
        assertEquals("已按已有结果收尾总结", maxResult.answer);

        // 2) 轮间取消：工具执行期间调用 dispose，不进入下一轮
        final AgentCall[] holder = new AgentCall[1];
        ((ToolService) root.get("agent.tools")).add(stubTool("cancel_me", args -> {
            holder[0].dispose();
            return "{\"done\":true}";
        }));
        root.scheduler.shutdown();

        root = Context.root();
        LlmClient cancelLlm = (h, t, s) -> LlmReply.toolCall("c1", "cancel_me", "{}");
        root.registry.use(AgentPlugin.INSTANCE, Maps.of("llm", cancelLlm, "maxSteps", 10))
                .await().join();
        ((ToolService) root.get("agent.tools")).add(stubTool("cancel_me", args -> {
            holder[0].dispose();
            return "{\"done\":true}";
        }));
        AgentService cancelAgent = root.get("agent");
        holder[0] = cancelAgent.run(new ArrayList<LlmMessage>(), "stop me");
        try {
            holder[0].completion().join();
            fail("expected cancellation");
        } catch (RuntimeException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            assertTrue(cause instanceof CancellationException || e instanceof CancellationException);
        }
        holder[0].finished().join();
    }

    private interface ToolBody {
        String run(String args) throws Exception;
    }

    private static Tool stubTool(final String name, final ToolBody body) {
        return new Tool() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return "test tool " + name;
            }

            @Override
            public String parametersSchema() {
                return "{\"type\":\"object\",\"properties\":{}}";
            }

            @Override
            public String run(String arguments) throws Exception {
                return body.run(arguments);
            }
        };
    }

}
