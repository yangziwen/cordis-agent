package cordis.agent.llm;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import cordis.agent.LlmMessage;
import cordis.agent.LlmReply;
import cordis.agent.Tool;
import cordis.agent.ToolCall;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link OpenAiLlmClient} 协议层单测：流式 delta 透传、tool_calls 分片聚合、缺 [DONE] flush、
 * 非流式解析、finish_reason 拦截、200 流内错误对象、半截 JSON 参数校验与缺失 tool_call id 防护。
 */
public class OpenAiLlmClientTest {

    private HttpServer server;
    private String baseUrl;
    private final AtomicReference<String> nextContentType = new AtomicReference<String>("text/event-stream; charset=utf-8");
    private final AtomicReference<String> nextBody = new AtomicReference<String>("");
    private final AtomicReference<String> lastAuth = new AtomicReference<String>();
    private final AtomicReference<String> lastRequestBody = new AtomicReference<String>();

    @Before
    public void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastRequestBody.set(readAll(exchange.getRequestBody()));
            byte[] bytes = nextBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", nextContentType.get());
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    @After
    public void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    public void streamTextDeltasAndToolCallAggregation() throws Exception {
        nextBody.set(
                "data: {\"choices\":[{\"delta\":{\"content\":\"先查\"},\"finish_reason\":null}]}\n\n"
                        + "data: {\"choices\":[{\"delta\":{\"content\":\"文件\"},\"finish_reason\":null}]}\n\n"
                        + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\","
                        + "\"function\":{\"name\":\"read_file\",\"arguments\":\"{\\\"path\\\":\"}}]},\"finish_reason\":null}]}\n\n"
                        + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
                        + "\"function\":{\"arguments\":\"\\\"a.md\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                        + "data: [DONE]\n\n");

        OpenAiLlmClient client = new OpenAiLlmClient(baseUrl, "sk-test", "deepseek-flash", true, 512);
        try {
            List<String> deltas = new ArrayList<String>();
            LlmReply reply = client.chat(
                    Collections.singletonList(LlmMessage.user("hello")),
                    Collections.<Tool>emptyList(),
                    "be concise",
                    deltas::add);

            assertEquals("Bearer sk-test", lastAuth.get());
            assertTrue(lastRequestBody.get().contains("\"stream\":true"));
            assertTrue(lastRequestBody.get().contains("\"max_tokens\":512"));
            assertEquals(Arrays.asList("先查", "文件"), deltas);
            assertEquals("先查文件", reply.content);
            assertEquals(1, reply.toolCalls.size());
            assertEquals("call_1", reply.toolCalls.get(0).id);
            assertEquals("read_file", reply.toolCalls.get(0).name);
            assertEquals("{\"path\":\"a.md\"}", reply.toolCalls.get(0).arguments);
        } finally {
            client.dispose();
        }
    }

    @Test
    public void streamWithoutDoneSentinelFlushesTrailingChunk() throws Exception {
        // 没有结尾空行也没有 [DONE]，依靠 SseParser.flush() 吐出最后一片
        nextBody.set("data: {\"choices\":[{\"delta\":{\"content\":\"尾片内容\"},\"finish_reason\":\"stop\"}]}");
        OpenAiLlmClient client = new OpenAiLlmClient(baseUrl, "sk-test", "deepseek-flash", true, 0);
        try {
            LlmReply reply = client.chat(
                    Collections.singletonList(LlmMessage.user("hi")),
                    Collections.<Tool>emptyList(),
                    "");
            assertEquals("尾片内容", reply.content);
        } finally {
            client.dispose();
        }
    }

    @Test
    public void nonStreamResponseParsesMessageAndIgnoresNullDelta() throws Exception {
        nextContentType.set("application/json; charset=utf-8");
        nextBody.set("{\"choices\":[{\"delta\":null,\"message\":{\"role\":\"assistant\","
                + "\"content\":\"非流式回答\",\"tool_calls\":[{\"id\":\"c9\",\"type\":\"function\","
                + "\"function\":{\"name\":\"list_dir\",\"arguments\":\"{\\\"path\\\":\\\".\\\"}\"}}]},"
                + "\"finish_reason\":\"tool_calls\"}]}");

        OpenAiLlmClient client = new OpenAiLlmClient(baseUrl, "sk-test", "deepseek-flash", false, 0);
        try {
            LlmReply reply = client.chat(
                    Collections.singletonList(LlmMessage.user("hi")),
                    Collections.<Tool>emptyList(),
                    "sys");
            assertEquals("非流式回答", reply.content);
            assertEquals(1, reply.toolCalls.size());
            assertEquals("list_dir", reply.toolCalls.get(0).name);
        } finally {
            client.dispose();
        }
    }

    @Test
    public void rejectsFinishLengthContentFilterStreamErrorBadArgsAndMissingId() throws Exception {
        OpenAiLlmClient client = new OpenAiLlmClient(baseUrl, "sk-test", "deepseek-flash", true, 0);
        try {
            // 1) finish_reason = length
            nextBody.set("data: {\"choices\":[{\"delta\":{\"content\":\"半截\"},\"finish_reason\":\"length\"}]}\n\ndata: [DONE]\n\n");
            try {
                client.chat(Collections.singletonList(LlmMessage.user("x")),
                        Collections.<Tool>emptyList(), "");
                fail("expected length truncation error");
            } catch (IOException e) {
                assertTrue(e.getMessage().contains("length"));
            }

            // 2) finish_reason = content_filter
            nextBody.set("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"content_filter\"}]}\n\ndata: [DONE]\n\n");
            try {
                client.chat(Collections.singletonList(LlmMessage.user("x")),
                        Collections.<Tool>emptyList(), "");
                fail("expected content_filter error");
            } catch (IOException e) {
                assertTrue(e.getMessage().contains("content filter") || e.getMessage().contains("content_filter"));
            }

            // 3) HTTP 200 流内塞 error 对象
            nextBody.set("data: {\"error\":{\"message\":\"rate limited\"}}\n\n");
            try {
                client.chat(Collections.singletonList(LlmMessage.user("x")),
                        Collections.<Tool>emptyList(), "");
                fail("expected stream error");
            } catch (IOException e) {
                assertTrue(e.getMessage().contains("rate limited"));
            }

            // 4) tool_calls 参数是半截非法 JSON
            nextBody.set("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\","
                    + "\"function\":{\"name\":\"read_file\",\"arguments\":\"{\\\"path\\\":\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n");
            try {
                client.chat(Collections.singletonList(LlmMessage.user("x")),
                        Collections.<Tool>emptyList(), "");
                fail("expected invalid JSON arguments error");
            } catch (Exception e) {
                assertTrue(e.getMessage().contains("invalid JSON") || e.getMessage().contains("JSON"));
            }

            // 5) 历史中 assistant tool_call 缺少 id 必须在发请求前拦住
            LlmMessage badAssistant = LlmMessage.assistant(
                    LlmReply.withToolCalls(Collections.singletonList(new ToolCall("", "read_file", "{}"))));
            try {
                client.chat(Collections.singletonList(badAssistant),
                        Collections.<Tool>emptyList(), "");
                fail("expected missing tool call id error");
            } catch (IllegalStateException e) {
                assertTrue(e.getMessage().contains("no id"));
            }
        } finally {
            client.dispose();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

}
