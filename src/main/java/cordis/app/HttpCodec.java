package cordis.app;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

/**
 * {@link AgentServer} 各 HTTP 处理器共用的编解码与参数解析工具（包内私有）。
 */
final class HttpCodec {

    static final ObjectMapper JSON = new ObjectMapper();

    /** 单个请求体上限，挡住「一条 curl 喂 500MB」这种内存事故 */
    private static final int MAX_REQUEST_BYTES = 1 << 20;

    private HttpCodec() {
    }

    static byte[] readBody(HttpExchange exchange) throws Exception {
        InputStream in = exchange.getRequestBody();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = in.read(buffer)) > 0) {
            if (out.size() + read > MAX_REQUEST_BYTES) {
                throw new IllegalArgumentException("request body exceeds "
                        + MAX_REQUEST_BYTES + " bytes");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    static boolean acceptsEventStream(HttpExchange exchange) {
        String accept = exchange.getRequestHeaders().getFirst("Accept");
        return accept != null && accept.contains("text/event-stream");
    }

    static void writeJson(HttpExchange exchange, int status, byte[] body) throws Exception {
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    static void writeError(HttpExchange exchange, int status, String message) {
        try {
            ObjectNode body = JSON.createObjectNode();
            body.put("error", message == null ? "" : message);
            writeJson(exchange, status, JSON.writeValueAsBytes(body));
        } catch (Exception ignored) {
            exchange.close();
        }
    }

    static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? "" : value.asText("").trim();
    }

    /** 取 query 参数（已 URL 解码）；缺失或非法编码都当空串，调用方自己定默认值 */
    static String queryParam(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getQuery();
        if (query == null || query.isEmpty()) {
            return "";
        }
        for (String pair : query.split("&")) {
            int cut = pair.indexOf('=');
            String key = cut < 0 ? pair : pair.substring(0, cut);
            if (!name.equals(key)) {
                continue;
            }
            String raw = cut < 0 ? "" : pair.substring(cut + 1);
            try {
                return URLDecoder.decode(raw, "UTF-8").trim();
            } catch (Exception e) {
                return "";
            }
        }
        return "";
    }

    static String brief(String text, int max) {
        if (text == null) {
            return "";
        }
        String flat = text.replace('\n', ' ').trim();
        return flat.length() > max ? flat.substring(0, max) + "..." : flat;
    }

    /**
     * 取最内层原因的消息：{@code Promise.join()} 会把异常包成
     * {@code IllegalStateException("promise rejected: ...")}，直接回给客户端
     * 会丢掉真正可读的那句话。
     */
    static String messageOf(Throwable error) {
        if (error == null) {
            return "";
        }
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.trim().isEmpty()
                ? current.getClass().getSimpleName() : message;
    }

}
