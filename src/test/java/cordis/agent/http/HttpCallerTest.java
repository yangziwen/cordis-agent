package cordis.agent.http;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import cordis.http.HttpAccessPolicy;
import okhttp3.OkHttpClient;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link HttpCaller} 单测：GET/POST 回显、重定向逐跳白名单校验（防 302 绕过）、
 * 重定向次数上限、大响应截断与二进制响应识别。
 */
public class HttpCallerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer server;
    private OkHttpClient httpClient;
    private String base;

    @Before
    public void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok", ex -> write(ex, 200, "text/plain; charset=utf-8",
                "hello-http".getBytes(StandardCharsets.UTF_8)));
        server.createContext("/echo", ex -> {
            String body = readAll(ex.getRequestBody());
            write(ex, 200, "application/json", ("{\"echo\":" + body + "}").getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/redir-ok", ex -> {
            ex.getResponseHeaders().set("Location", "/ok");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.createContext("/redir-ssrf", ex -> {
            ex.getResponseHeaders().set("Location", "http://169.254.169.254/latest/meta-data");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.createContext("/redir-loop", ex -> {
            ex.getResponseHeaders().set("Location", "/redir-loop");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.createContext("/large", ex -> {
            byte[] payload = new byte[200];
            for (int i = 0; i < payload.length; i++) {
                payload[i] = 'A';
            }
            write(ex, 200, "text/plain", payload);
        });
        server.createContext("/binary", ex -> write(ex, 200, "application/octet-stream",
                new byte[]{0x89 - 256, 0x50, 0x4e, 0x47, 0x00, 0x01}));
        server.start();

        base = "http://127.0.0.1:" + server.getAddress().getPort();
        httpClient = new OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build();
    }

    @After
    public void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        if (httpClient != null) {
            httpClient.dispatcher().executorService().shutdown();
            httpClient.connectionPool().evictAll();
        }
    }

    @Test
    public void getAndPostWithinAllowlist() throws Exception {
        HttpCaller caller = new HttpCaller(httpClient, HttpAccessPolicy.hosts("127.0.0.1"), 4096, 3);

        JsonNode get = JSON.readTree(caller.execute("GET", base + "/ok",
                Collections.<String, String>emptyMap(), null, null));
        assertEquals(200, get.path("status").asInt());
        assertEquals("hello-http", get.path("body").asText());
        assertFalse(get.path("truncated").asBoolean());
        assertFalse(get.path("binary").asBoolean());

        JsonNode post = JSON.readTree(caller.execute("POST", base + "/echo",
                Collections.<String, String>emptyMap(), "{\"k\":1}", "application/json"));
        assertEquals(200, post.path("status").asInt());
        assertTrue(post.path("body").asText().contains("\"k\":1"));
    }

    @Test
    public void redirectHopByHopValidationAndLoopCap() throws Exception {
        HttpCaller caller = new HttpCaller(httpClient, HttpAccessPolicy.hosts("127.0.0.1"), 4096, 2);

        // 同白名单内的 302 正常跟随
        JsonNode followed = JSON.readTree(caller.execute("GET", base + "/redir-ok",
                Collections.<String, String>emptyMap(), null, null));
        assertEquals(200, followed.path("status").asInt());
        assertEquals("hello-http", followed.path("body").asText());
        assertTrue(followed.path("url").asText().endsWith("/ok"));

        // 302 跳到非白名单内网元数据地址：必须在第二跳被策略拦截
        try {
            caller.execute("GET", base + "/redir-ssrf",
                    Collections.<String, String>emptyMap(), null, null);
            fail("expected redirect target denial");
        } catch (SecurityException e) {
            assertTrue(e.getMessage().contains("169.254.169.254"));
        }

        // 重定向死循环超限
        try {
            caller.execute("GET", base + "/redir-loop",
                    Collections.<String, String>emptyMap(), null, null);
            fail("expected too many redirects");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("too many redirects"));
        }
    }

    @Test
    public void truncatesOversizedBodyAndFlagsBinary() throws Exception {
        HttpCaller caller = new HttpCaller(httpClient, HttpAccessPolicy.hosts("127.0.0.1"), 64, 3);

        JsonNode large = JSON.readTree(caller.execute("GET", base + "/large",
                Collections.<String, String>emptyMap(), null, null));
        assertTrue(large.path("truncated").asBoolean());
        assertEquals(64, large.path("bytes").asInt());
        assertEquals(64, large.path("body").asText().length());

        JsonNode bin = JSON.readTree(caller.execute("GET", base + "/binary",
                Collections.<String, String>emptyMap(), null, null));
        assertTrue(bin.path("binary").asBoolean());
        assertTrue(bin.path("body").isMissingNode());
    }

    private static void write(com.sun.net.httpserver.HttpExchange ex, int status,
                              String contentType, byte[] bytes) throws IOException {
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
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
