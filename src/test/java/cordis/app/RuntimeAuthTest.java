package cordis.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 运行期无 Key 启动、内存态 API Key 录入（{@code POST /auth}）、{@code max_tokens=1}
 * 实测校验及运行期切换模型/网关的端到端测试。
 */
public class RuntimeAuthTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    public void deferredInMemoryAuthAndModelSwitching() throws Exception {
        final AtomicReference<JsonNode> lastGatewayReq = new AtomicReference<JsonNode>();
        final AtomicReference<String> lastAuthHeader = new AtomicReference<String>();

        HttpServer mockGateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockGateway.createContext("/v1/chat/completions", exchange -> {
            byte[] body = readAll(exchange.getRequestBody());
            JsonNode req = JSON.readTree(body);
            lastGatewayReq.set(req);
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            lastAuthHeader.set(auth);

            if (!"Bearer sk-valid-key".equals(auth)) {
                byte[] err = "{\"error\":{\"message\":\"invalid api key\"}}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(401, err.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(err);
                }
                return;
            }

            String model = req.path("model").asText();
            if ("bad-model".equals(model)) {
                byte[] err = "{\"error\":{\"message\":\"model not found: bad-model\"}}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(404, err.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(err);
                }
                return;
            }

            boolean stream = req.path("stream").asBoolean(false);
            if ("json-only-model".equals(model) || !stream) {
                // 兼容忽略 stream=true 直接返回 JSON 的网关（含 finish_reason=length）
                byte[] resp = ("{\"choices\":[{\"finish_reason\":\"length\","
                        + "\"message\":{\"role\":\"assistant\",\"content\":\"H\"}}]}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(resp);
                }
            } else {
                String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"来自 " + model
                        + " 的回答\"},\"finish_reason\":null}]}\n\n"
                        + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n";
                byte[] resp = sse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, resp.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(resp);
                }
            }
        });
        mockGateway.start();

        Path root = Files.createTempDirectory("cordis-runtime-auth-");
        String gatewayUrl = "http://127.0.0.1:" + mockGateway.getAddress().getPort() + "/v1";
        AgentServer server = new AgentServer(new ServerConfig()
                .port(0)
                .root(root)
                .memory(root.resolve("test.db"))
                .baseUrl(gatewayUrl)
                .model("deepseek-flash")
                .apiKey(null)).start();

        try {
            String base = "http://" + AgentServer.DEFAULT_HOST + ":" + server.port();

            // 1. 无 Key 启动成功，但 authReady=false，/chat 被 401 拦住
            JsonNode health0 = getJson(base + "/health");
            assertFalse(health0.path("authReady").asBoolean());
            assertTrue(health0.path("authConfigurable").asBoolean());
            assertEquals(gatewayUrl, health0.path("baseUrl").asText());
            assertEquals("deepseek-flash", health0.path("model").asText());

            HttpResult chatBlocked = postRaw(base + "/chat",
                    "{\"session\":\"s1\",\"message\":\"hi\"}");
            assertEquals(401, chatBlocked.status);

            // 2. 录入错误 Key → /auth 走 max_tokens=1 实测并拒绝，状态仍为未就绪
            HttpResult badAuth = postRaw(base + "/auth",
                    "{\"apiKey\":\"sk-wrong\",\"baseUrl\":\"" + gatewayUrl
                            + "\",\"model\":\"deepseek-flash\"}");
            assertEquals(401, badAuth.status);
            assertTrue(badAuth.body.contains("invalid api key"));
            assertEquals(1, lastGatewayReq.get().path("max_tokens").asInt());
            assertTrue(lastGatewayReq.get().path("stream").asBoolean(false));
            assertFalse(getJson(base + "/health").path("authReady").asBoolean());

            // 3. 录入有效 Key + 新模型名 → 校验通过，不回显 Key，/health 与 /chat 均生效
            HttpResult okAuth = postRaw(base + "/auth",
                    "{\"apiKey\":\"sk-valid-key\",\"baseUrl\":\"" + gatewayUrl
                            + "\",\"model\":\"deepseek-chat\"}");
            assertEquals(200, okAuth.status);
            assertFalse("apiKey must never be echoed back", okAuth.body.contains("sk-valid-key"));
            JsonNode okJson = JSON.readTree(okAuth.body);
            assertTrue(okJson.path("authReady").asBoolean());
            assertEquals("deepseek-chat", okJson.path("model").asText());

            JsonNode health1 = getJson(base + "/health");
            assertTrue(health1.path("authReady").asBoolean());
            assertEquals("deepseek-chat", health1.path("model").asText());

            HttpResult chatOk = postRaw(base + "/chat",
                    "{\"session\":\"s1\",\"message\":\"你好\"}");
            assertEquals(200, chatOk.status);
            assertTrue(chatOk.body.contains("来自 deepseek-chat 的回答"));

            // 4. 仅切换模型（apiKey 留空）→ 自动沿用内存中的 Key；坏模型校验失败不破坏原配置
            HttpResult badModel = postRaw(base + "/auth",
                    "{\"apiKey\":\"\",\"baseUrl\":\"" + gatewayUrl + "\",\"model\":\"bad-model\"}");
            assertEquals(401, badModel.status);
            assertTrue(badModel.body.contains("model not found"));
            assertEquals("deepseek-chat", getJson(base + "/health").path("model").asText());

            HttpResult switched = postRaw(base + "/auth",
                    "{\"apiKey\":\"\",\"baseUrl\":\"" + gatewayUrl + "\",\"model\":\"deepseek-reasoner\"}");
            assertEquals(200, switched.status);
            assertEquals("Bearer sk-valid-key", lastAuthHeader.get());
            assertEquals("deepseek-reasoner", getJson(base + "/health").path("model").asText());

            // 5. 网关返回非流式 JSON（忽略 stream=true）同样兼容校验通过
            HttpResult jsonOnly = postRaw(base + "/auth",
                    "{\"apiKey\":\"\",\"baseUrl\":\"" + gatewayUrl + "\",\"model\":\"json-only-model\"}");
            assertEquals(200, jsonOnly.status);
            assertEquals("json-only-model", getJson(base + "/health").path("model").asText());
        } finally {
            server.close();
            mockGateway.stop(0);
        }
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

    private static HttpResult postRaw(String url, String body) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        try {
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String text = stream == null ? "" : new String(readAll(stream), StandardCharsets.UTF_8);
            return new HttpResult(code, text);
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

    private static final class HttpResult {

        final int status;

        final String body;

        HttpResult(int status, String body) {
            this.status = status;
            this.body = body;
        }

    }

}
