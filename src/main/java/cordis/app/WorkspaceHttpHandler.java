package cordis.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cordis.fs.FileEntry;
import cordis.fs.FileSystemService;

/**
 * 网页控制台静态资源与工作区文件端点处理器（包内私有）：
 * 负责 {@code /}、{@code /vendor/*}、{@code /files}、{@code /reveal}、{@code /media}。
 */
final class WorkspaceHttpHandler {

    private static final Logger LOG = LoggerFactory.getLogger(AgentServer.class);

    /** 网页控制台的 classpath 位置；页面是单文件，读到内存后不再重复读盘 */
    private static final String WEB_PAGE = "/web/index.html";

    /** /media 单文件上限：32 MB，超过按 413 拒绝，不流式 */
    private static final long MAX_MEDIA_BYTES = 32L * 1024 * 1024;

    /** `/reveal` 等子进程的上限：它占着一个 HTTP 线程，不能无限等 */
    private static final int REVEAL_TIMEOUT_SECONDS = 5;

    /** 图片 MIME 白名单：只认这些扩展名，其余一律拒绝（与 nosniff 双保险） */
    private static final Map<String, String> MEDIA_TYPES = mediaTypes();

    /**
     * 页面依赖的第三方静态资源：文件名 → Content-Type。<b>白名单</b>，
     * 请求路径不参与拼 classpath 名字，所以 {@code /vendor/../application.properties}
     * 这类穿越读不到任何东西。
     */
    private static final Map<String, String> VENDOR = new LinkedHashMap<String, String>();

    static {
        VENDOR.put("marked.umd.js", "application/javascript; charset=utf-8");
        VENDOR.put("logo.png", "image/png");
    }

    private final Supplier<FileSystemService> fsSupplier;

    /** 静态资源字节缓存：内容随 jar 版本固定，运行期不会变，读一次就够 */
    private final Map<String, byte[]> vendorBytes = new ConcurrentHashMap<String, byte[]>();

    /** 网页控制台字节；首次请求时从 classpath 读入，之后复用 */
    private volatile byte[] webBytes;

    WorkspaceHttpHandler(Supplier<FileSystemService> fsSupplier) {
        this.fsSupplier = fsSupplier;
    }

    /**
     * 网页控制台入口：和 API 同源，页面直接用相对路径打 /chat、/health，
     * 根上下文只认 {@code /} 与 {@code /index.html}，其余回 404。
     */
    void handleIndex(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (!"/".equals(path) && !"/index.html".equals(path)) {
            HttpCodec.writeError(exchange, 404, "no such resource: " + path);
            return;
        }
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            HttpCodec.writeError(exchange, 405, "use GET");
            return;
        }
        byte[] page = webPage();
        if (page == null) {
            HttpCodec.writeError(exchange, 500, "classpath resource " + WEB_PAGE + " is missing");
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.sendResponseHeaders(200, page.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(page);
        }
    }

    /** 页面用的第三方静态资源，例如 {@code /vendor/marked.umd.js} */
    void handleVendor(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            HttpCodec.writeError(exchange, 405, "use GET");
            return;
        }
        String path = exchange.getRequestURI().getPath();
        String name = path.substring("/vendor/".length());
        String type = VENDOR.get(name);
        if (type == null) {
            HttpCodec.writeError(exchange, 404, "no such asset: " + name);
            return;
        }
        byte[] body = vendorBytes(name);
        if (body == null) {
            HttpCodec.writeError(exchange, 500, "classpath resource /web/vendor/" + name + " is missing");
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.getResponseHeaders().set("Cache-Control", "public, max-age=86400");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    /** 工作区目录树数据源：网页右栏展开一层就请求一次，不递归 */
    void handleFiles(HttpExchange exchange) {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            HttpCodec.writeError(exchange, 405, "use GET");
            return;
        }
        try {
            FileSystemService fs = fsSupplier.get();
            if (fs == null) {
                HttpCodec.writeError(exchange, 400, "filesystem is not enabled");
                return;
            }
            String path = HttpCodec.queryParam(exchange, "path");
            if (path.isEmpty()) {
                path = ".";
            }
            List<FileEntry> entries = fs.listSync(path);
            ObjectNode body = HttpCodec.JSON.createObjectNode();
            body.put("path", path);
            ArrayNode items = body.putArray("entries");
            for (FileEntry entry : entries) {
                ObjectNode item = items.addObject();
                item.put("name", entry.name);
                item.put("type", entry.directory ? "dir" : "file");
                item.put("sizeBytes", entry.sizeBytes);
            }
            HttpCodec.writeJson(exchange, 200, HttpCodec.JSON.writeValueAsBytes(body));
        } catch (IllegalArgumentException e) {
            HttpCodec.writeError(exchange, 400, HttpCodec.messageOf(e));
        } catch (Exception e) {
            LOG.warn("files failed", e);
            HttpCodec.writeError(exchange, 500, HttpCodec.messageOf(e));
        }
    }

    /** 把工作区里的一项交给操作系统的文件管理器（访达/资源管理器）定位打开 */
    void handleReveal(HttpExchange exchange) {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            HttpCodec.writeError(exchange, 405, "use POST");
            return;
        }
        try {
            JsonNode request = HttpCodec.JSON.readTree(HttpCodec.readBody(exchange));
            String path = HttpCodec.text(request, "path");
            if (path.isEmpty()) {
                path = ".";
            }
            FileSystemService fs = fsSupplier.get();
            if (fs == null) {
                HttpCodec.writeError(exchange, 400, "filesystem is not enabled");
                return;
            }
            Path target = fs.absoluteSync(path);
            if (!Files.exists(target)) {
                HttpCodec.writeError(exchange, 404, "no such path: " + path);
                return;
            }
            revealInFileManager(target);
            ObjectNode body = HttpCodec.JSON.createObjectNode();
            body.put("path", path);
            body.put("target", target.toString());
            body.put("opened", true);
            HttpCodec.writeJson(exchange, 200, HttpCodec.JSON.writeValueAsBytes(body));
        } catch (IllegalArgumentException e) {
            HttpCodec.writeError(exchange, 400, HttpCodec.messageOf(e));
        } catch (Exception e) {
            LOG.warn("reveal failed", e);
            HttpCodec.writeError(exchange, 500, HttpCodec.messageOf(e));
        }
    }

    /**
     * 把工作区里的一张图片以白名单 Content-Type 直接供出，供网页控制台内联图片与查看器使用。
     * SVG 附 CSP sandbox；HEAD 返回 {@code X-Media-Size}。
     */
    void handleMedia(HttpExchange exchange) {
        String method = exchange.getRequestMethod();
        if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
            HttpCodec.writeError(exchange, 405, "use GET");
            return;
        }
        try {
            FileSystemService fs = fsSupplier.get();
            if (fs == null) {
                HttpCodec.writeError(exchange, 400, "filesystem is not enabled");
                return;
            }
            String raw = HttpCodec.queryParam(exchange, "path");
            if (raw.isEmpty()) {
                HttpCodec.writeError(exchange, 400, "path is required");
                return;
            }
            Path target = fs.absoluteSync(raw);
            String mime = mediaMime(target.getFileName() == null
                    ? "" : target.getFileName().toString());
            if (mime == null) {
                HttpCodec.writeError(exchange, 415, "unsupported media type");
                return;
            }
            if (!Files.isRegularFile(target)) {
                HttpCodec.writeError(exchange, 404, "no such file: " + raw);
                return;
            }
            long size = Files.size(target);
            if (size > MAX_MEDIA_BYTES) {
                HttpCodec.writeError(exchange, 413, "media too large: " + size + " bytes");
                return;
            }
            Headers headers = exchange.getResponseHeaders();
            headers.set("Content-Type", mime);
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Cache-Control", "no-store");
            headers.set("X-Media-Size", String.valueOf(size));
            if ("image/svg+xml".equals(mime)) {
                headers.set("Content-Security-Policy",
                        "default-src 'none'; style-src 'unsafe-inline'; sandbox");
                headers.set("Content-Disposition", "inline");
            }
            if (!"HEAD".equalsIgnoreCase(method)) {
                exchange.sendResponseHeaders(200, size);
                try (InputStream in = Files.newInputStream(target);
                     OutputStream out = exchange.getResponseBody()) {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = in.read(buffer)) > 0) {
                        out.write(buffer, 0, read);
                    }
                }
            } else {
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
            }
        } catch (IllegalArgumentException e) {
            HttpCodec.writeError(exchange, 400, HttpCodec.messageOf(e));
        } catch (Exception e) {
            LOG.warn("media failed", e);
            HttpCodec.writeError(exchange, 500, HttpCodec.messageOf(e));
        }
    }

    private byte[] webPage() {
        byte[] cached = webBytes;
        if (cached != null) {
            return cached;
        }
        InputStream in = AgentServer.class.getResourceAsStream(WEB_PAGE);
        if (in == null) {
            LOG.warn("web page missing: {}", WEB_PAGE);
            return null;
        }
        try (InputStream stream = in) {
            webBytes = readStream(stream);
            return webBytes;
        } catch (Exception e) {
            LOG.warn("web page unreadable: {}", WEB_PAGE, e);
            return null;
        }
    }

    private byte[] vendorBytes(String name) {
        byte[] cached = vendorBytes.get(name);
        if (cached != null) {
            return cached;
        }
        InputStream in = AgentServer.class.getResourceAsStream("/web/vendor/" + name);
        if (in == null) {
            LOG.warn("vendor asset missing: /web/vendor/{}", name);
            return null;
        }
        try (InputStream stream = in) {
            byte[] bytes = readStream(stream);
            vendorBytes.put(name, bytes);
            return bytes;
        } catch (Exception e) {
            LOG.warn("vendor asset unreadable: /web/vendor/{}", name, e);
            return null;
        }
    }

    private static byte[] readStream(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) > 0) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static void revealInFileManager(Path target) throws Exception {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        Path dir = Files.isDirectory(target) ? target : target.getParent();
        List<String> command;
        if (os.contains("mac")) {
            command = Arrays.asList("open", "-R", target.toString());
        } else if (os.contains("win")) {
            command = Arrays.asList("explorer", "/select," + target);
        } else if (dir != null) {
            command = Arrays.asList("xdg-open", dir.toString());
        } else {
            throw new IllegalStateException("cannot locate parent of " + target);
        }
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (InputStream in = process.getInputStream()) {
            byte[] buffer = new byte[1024];
            int read;
            while ((read = in.read(buffer)) > 0 && output.size() < 4096) {
                output.write(buffer, 0, read);
            }
        }
        if (!process.waitFor(REVEAL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("超时：" + String.join(" ", command));
        }
        int code = process.exitValue();
        if (code != 0) {
            String detail = new String(output.toByteArray(), StandardCharsets.UTF_8).trim();
            throw new IllegalStateException(command.get(0) + " 退出码 " + code
                    + (detail.isEmpty() ? "" : "：" + detail));
        }
    }

    private static Map<String, String> mediaTypes() {
        Map<String, String> map = new LinkedHashMap<String, String>();
        map.put("png", "image/png");
        map.put("jpg", "image/jpeg");
        map.put("jpeg", "image/jpeg");
        map.put("gif", "image/gif");
        map.put("webp", "image/webp");
        map.put("svg", "image/svg+xml");
        map.put("bmp", "image/bmp");
        map.put("ico", "image/x-icon");
        map.put("avif", "image/avif");
        return map;
    }

    private static String mediaMime(String fileName) {
        int dot = fileName.lastIndexOf('.');
        String ext = dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        return MEDIA_TYPES.get(ext);
    }

}
