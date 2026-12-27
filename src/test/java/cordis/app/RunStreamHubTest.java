package cordis.app;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.Test;

import cordis.agent.LlmClient;
import cordis.agent.LlmMessage;
import cordis.agent.LlmReply;
import cordis.agent.Tool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * {@link RunStreamHub} 与 {@link AgentServer} 断线续接（{@code GET /stream}、
 * {@code POST /history}、{@code GET /sessions}）单测与端到端 HTTP 验证。
 */
public class RunStreamHubTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    public void coalescesDeltasInReplayAndPreservesOrderWithEvents() throws Exception {
        RunStreamHub hub = new RunStreamHub(JSON, 200L);
        RunStreamHub.Run run = hub.open("s-1", "你好", Collections.<LlmMessage>emptyList());

        run.publish(map("type", "step", "index", 1));
        run.publishDelta("你");
        run.publishDelta("好");
        run.publishDelta("世界");
        run.publish(map("type", "tool_start", "name", "read_file"));
        run.publishDelta("收尾");
        hub.finish(run, map("type", "final", "answer", "收尾"));

        // 结束后仍可按 runId 查到近期 run 并完整重放
        RunStreamHub.Run found = hub.find("s-1", run.runId());
        assertNotNull(found);
        assertNull(hub.current("s-1"));
        assertNull(hub.find("other-session", run.runId()));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        found.streamTo(out);
        List<JsonNode> frames = parseSse(out.toString(StandardCharsets.UTF_8.name()));
        assertEquals(5, frames.size());
        assertEquals("step", frames.get(0).path("type").asText());
        assertEquals("delta", frames.get(1).path("type").asText());
        assertEquals("你好世界", frames.get(1).path("text").asText());
        assertEquals("tool_start", frames.get(2).path("type").asText());
        assertEquals("delta", frames.get(3).path("type").asText());
        assertEquals("收尾", frames.get(3).path("text").asText());
        assertEquals("final", frames.get(4).path("type").asText());

        // clearRecent 后不可再重放
        hub.clearRecent("s-1");
        assertNull(hub.find("s-1", run.runId()));
    }

    @Test
    public void brokenSubscriberDetachesImmediatelyWithoutAffectingLiveSubscriber() throws Exception {
        RunStreamHub hub = new RunStreamHub(JSON, 200L);
        RunStreamHub.Run run = hub.open("s-2", "hello", Collections.<LlmMessage>emptyList());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch brokenFailed = new CountDownLatch(1);
            // 订阅方 1：第一次写就模拟客户端断开
            OutputStream brokenOut = new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    throw new IOException("broken pipe");
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    throw new IOException("broken pipe");
                }
            };
            Future<?> f1 = pool.submit(() -> {
                try {
                    run.streamTo(brokenOut);
                } catch (IOException expected) {
                    brokenFailed.countDown();
                }
            });

            // 订阅方 2：正常接收全程
            ByteArrayOutputStream goodOut = new ByteArrayOutputStream();
            Future<?> f2 = pool.submit(() -> {
                try {
                    run.streamTo(goodOut);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });

            // 等两个订阅方都挂上
            long deadline = System.currentTimeMillis() + 2000L;
            while (run.subscriberCount() < 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L);
            }
            assertEquals(2, run.subscriberCount());

            run.publishDelta("first-");
            assertTrue("broken subscriber should detach on IOException",
                    brokenFailed.await(2, TimeUnit.SECONDS));
            f1.get(2, TimeUnit.SECONDS);

            // 断连订阅方已摘除，只剩正常订阅方
            assertEquals(1, run.subscriberCount());
            run.publishDelta("second");
            hub.finish(run, map("type", "final", "answer", "first-second"));

            f2.get(2, TimeUnit.SECONDS);
            List<JsonNode> frames = parseSse(goodOut.toString(StandardCharsets.UTF_8.name()));
            assertEquals(3, frames.size());
            assertEquals("first-", frames.get(0).path("text").asText());
            assertEquals("second", frames.get(1).path("text").asText());
            assertEquals("final", frames.get(2).path("type").asText());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void serverReconnectsMidStreamAfterClientRefresh() throws Exception {
        Path root = Files.createTempDirectory("cordis-stream-reconnect-");
        CountDownLatch firstDeltaSent = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);

        LlmClient streamingLlm = new LlmClient() {
            @Override
            public LlmReply chat(List<LlmMessage> history, List<Tool> tools, String systemPrompt) {
                return LlmReply.answer("前半段-后半段");
            }

            @Override
            public LlmReply chat(List<LlmMessage> history, List<Tool> tools, String systemPrompt,
                                 Consumer<String> onDelta) throws Exception {
                if (onDelta != null) {
                    onDelta.accept("前半段");
                }
                firstDeltaSent.countDown();
                assertTrue("test timed out waiting for reconnect",
                        allowFinish.await(10, TimeUnit.SECONDS));
                if (onDelta != null) {
                    onDelta.accept("-后半段");
                }
                return LlmReply.answer("前半段-后半段");
            }
        };

        AgentServer server = new AgentServer(new AgentServer.Config()
                .port(0)
                .root(root)
                .memory(root.resolve("test.db"))
                .llm(streamingLlm)).start();
        try {
            String base = "http://" + AgentServer.DEFAULT_HOST + ":" + server.port();
            String session = "web-refresh-test";

            // 1. 客户端 A 发起流式 /chat，收到首个 delta 后直接断开连接（模拟刷新页面）
            HttpURLConnection conn1 = (HttpURLConnection) new URL(base + "/chat").openConnection();
            conn1.setRequestMethod("POST");
            conn1.setDoOutput(true);
            conn1.setRequestProperty("Content-Type", "application/json");
            conn1.setRequestProperty("Accept", "text/event-stream");
            byte[] reqBytes = ("{\"session\":\"" + session + "\",\"message\":\"请测试续接\",\"stream\":true}")
                    .getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = conn1.getOutputStream()) {
                out.write(reqBytes);
            }
            assertEquals(200, conn1.getResponseCode());
            assertTrue(firstDeltaSent.await(5, TimeUnit.SECONDS));
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn1.getInputStream(), StandardCharsets.UTF_8))) {
                boolean sawDelta = false;
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("data: ")) {
                        JsonNode ev = JSON.readTree(line.substring(6));
                        if ("delta".equals(ev.path("type").asText())) {
                            assertEquals("前半段", ev.path("text").asText());
                            sawDelta = true;
                            break;
                        }
                    }
                }
                assertTrue("client 1 should have seen initial delta before refresh", sawDelta);
            }
            conn1.disconnect();

            // 2. 刷新后的新页面先调 /history 与 /sessions：能看到 running:true 且无重复消息
            JsonNode historyRunning = postJson(base + "/history",
                    "{\"session\":\"" + session + "\"}");
            assertTrue(historyRunning.path("running").asBoolean());
            assertEquals("请测试续接", historyRunning.path("activeMessage").asText());
            assertEquals(0, historyRunning.path("messages").size());
            String runId = historyRunning.path("runId").asText();
            assertFalse(runId.isEmpty());

            JsonNode sessionsRunning = getJson(base + "/sessions");
            assertEquals(1, sessionsRunning.path("count").asInt());
            assertEquals(session, sessionsRunning.path("sessions").get(0).path("id").asText());
            assertTrue(sessionsRunning.path("sessions").get(0).path("running").asBoolean());

            // 3. 新页面通过 GET /stream 挂回同一轮：拿到重放的 step + 前半段，放行后再拿到后半段 + final
            HttpURLConnection conn2 = (HttpURLConnection) new URL(
                    base + "/stream?session=" + session + "&runId=" + runId).openConnection();
            conn2.setRequestMethod("GET");
            conn2.setRequestProperty("Accept", "text/event-stream");
            assertEquals(200, conn2.getResponseCode());

            List<JsonNode> reconnected = new ArrayList<JsonNode>();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn2.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                boolean released = false;
                while ((line = reader.readLine()) != null) {
                    if (!line.startsWith("data: ")) {
                        continue;
                    }
                    JsonNode ev = JSON.readTree(line.substring(6));
                    reconnected.add(ev);
                    if (!released && "delta".equals(ev.path("type").asText())
                            && "前半段".equals(ev.path("text").asText())) {
                        released = true;
                        allowFinish.countDown();
                    }
                }
            }
            conn2.disconnect();

            StringBuilder combined = new StringBuilder();
            JsonNode finalEv = null;
            for (JsonNode ev : reconnected) {
                if ("delta".equals(ev.path("type").asText())) {
                    combined.append(ev.path("text").asText());
                } else if ("final".equals(ev.path("type").asText())) {
                    finalEv = ev;
                }
            }
            assertEquals("前半段-后半段", combined.toString());
            assertNotNull("reconnected client should receive final event", finalEv);
            assertEquals("前半段-后半段", finalEv.path("answer").asText());
            assertEquals("ANSWERED", finalEv.path("stopReason").asText());

            // 4. 跑完后 /history 返回 running:false 且包含完整落库的问答；无活跃轮次时 /stream 回 204
            JsonNode historyAfter = postJson(base + "/history",
                    "{\"session\":\"" + session + "\"}");
            assertFalse(historyAfter.path("running").asBoolean());
            assertEquals(2, historyAfter.path("messages").size());
            assertEquals("请测试续接", historyAfter.path("messages").get(0).path("content").asText());
            assertEquals("前半段-后半段", historyAfter.path("messages").get(1).path("content").asText());

            HttpURLConnection idleStream = (HttpURLConnection) new URL(
                    base + "/stream?session=" + session).openConnection();
            idleStream.setRequestMethod("GET");
            assertEquals(204, idleStream.getResponseCode());
            idleStream.disconnect();
        } finally {
            allowFinish.countDown();
            server.close();
        }
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    private static List<JsonNode> parseSse(String raw) throws Exception {
        List<JsonNode> out = new ArrayList<JsonNode>();
        for (String line : raw.split("\n")) {
            if (line.startsWith("data: ")) {
                out.add(JSON.readTree(line.substring(6)));
            }
        }
        return out;
    }

    private static JsonNode getJson(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("GET");
        try {
            assertEquals(200, conn.getResponseCode());
            return JSON.readTree(readAll(conn.getInputStream()));
        } finally {
            conn.disconnect();
        }
    }

    private static JsonNode postJson(String url, String body) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        try {
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            }
            assertEquals(200, conn.getResponseCode());
            return JSON.readTree(readAll(conn.getInputStream()));
        } finally {
            conn.disconnect();
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = stream.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

}
