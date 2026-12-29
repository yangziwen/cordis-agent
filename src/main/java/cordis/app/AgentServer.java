package cordis.app;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cordis.agent.CompactionPolicy;
import cordis.agent.LlmClient;
import cordis.agent.MemoryPlugin;
import cordis.agent.SessionService;
import cordis.agent.SystemProvider;
import cordis.agent.Tool;
import cordis.agent.ToolComponent;
import cordis.agent.ToolService;
import cordis.agent.browser.cdp.CdpTools;
import cordis.agent.kit.AgentKitPlugin;
import cordis.agent.kit.HttpKitPlugin;
import cordis.agent.kit.ShellKitPlugin;
import cordis.browser.cdp.CdpBrowserPlugin;
import cordis.browser.cdp.CdpBrowserService;
import cordis.core.Context;
import cordis.core.Disposable;
import cordis.core.Fiber;
import cordis.fs.ApprovalGate;
import cordis.fs.FileSystemPlugin;
import cordis.fs.FileSystemService;
import cordis.http.HttpAccessPolicy;
import cordis.shell.ApprovalBoard;
import cordis.shell.ShellService;
import cordis.skill.SkillPlugin;
import cordis.skill.SkillService;
import cordis.sqlite.SqlitePlugin;
import cordis.util.Maps;

/**
 * 可独立运行的 agent 服务：装配内核与全部能力插件，通过 HTTP / SSE 暴露对话、
 * 工作区与控制台接口。配套控制台客户端见 {@link AgentCli}，配置见 {@link ServerConfig}。
 *
 * <pre>
 *   export CORDIS_JAVA_API_KEY=xxx
 *   java -jar target/cordis-java.jar server --port 9000 --root ~/agent-ws --allow-write
 *
 *   # 另一个终端
 *   java -jar target/cordis-java.jar cli
 * </pre>
 *
 * <h3>职责拆分（包内协作类）</h3>
 *
 * <ul>
 *   <li>本类：生命周期装配、路由注册、{@code /health} 与 {@code /approvals}；</li>
 *   <li>{@link ServerConfig} + {@link ConfigParser}：公开配置模型与 CLI / {@code cordis.config} 解析；</li>
 *   <li>{@link ChatHttpHandler} + {@link RunStreamHub}：对话、断线续接 SSE、会话历史与打断；</li>
 *   <li>{@link WorkspaceHttpHandler}：网页控制台、静态白名单、目录树、系统定位与图片供出；</li>
 *   <li>{@link MemoryStorePolicy}：外部隔离记忆库路径推导与写删硬保护；</li>
 *   <li>{@link ServerConsole}：启动 Banner 与 {@code --help} 控制台输出。</li>
 * </ul>
 *
 * <p>回归与自测见 {@code cordis.demo.AgentServerDemo}。
 */
public final class AgentServer implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(AgentServer.class);

    public static final int DEFAULT_PORT = 8787;

    public static final String DEFAULT_HOST = "127.0.0.1";

    public static final String DEFAULT_BASE_URL = "https://api.deepseek.com";

    public static final String DEFAULT_MODEL = "deepseek-flash";

    public static final String ENV_API_KEY = "CORDIS_JAVA_API_KEY";

    public static final String ENV_BASE_URL = "CORDIS_JAVA_BASE_URL";

    public static final String ENV_MODEL = "CORDIS_JAVA_MODEL";

    /** 单次响应的输出上限（{@code max_tokens}）。不设则不下发，由网关默认值决定 */
    public static final String ENV_MAX_TOKENS = "CORDIS_JAVA_MAX_TOKENS";

    /** 显式指定记忆库 SQLite 路径（等价于 {@code --memory}） */
    public static final String ENV_MEMORY = "CORDIS_JAVA_MEMORY";

    /** 显式指定配置文件路径（等价于 {@code --config}） */
    public static final String ENV_CONFIG = "CORDIS_CONFIG";

    /** 默认自动发现的配置文件名（先找 {@code -Dcordis.home} 目录，再找当前目录） */
    public static final String DEFAULT_CONFIG_FILE = "cordis.config";

    /** 绿色包启动脚本传入的安装根目录属性，用于定位同级 {@code cordis.config} */
    public static final String PROP_HOME = "cordis.home";

    /** CDP 引擎的 Chrome 路径（等价于 --cdp-chrome） */
    static final String ENV_CDP_CHROME = "CORDIS_JAVA_CDP_CHROME";

    private static final int HTTP_THREADS = 16;

    private static final String BASE_SYSTEM =
            "你可以调用工具。system 里如果有技能清单，遇到匹配的任务必须先 use_skill"
                    + " 加载该技能的正文，再严格按正文的指引操作；不得仅凭清单里的描述直接动手。"
                    + "回答用中文，简洁。"
                    + "要展示工作区里的图片（模型生成的 SVG/PNG、浏览器截图等），回答里用 Markdown"
                    + " 图片语法 ![说明](工作区相对路径) 引用，控制台会直接渲染；"
                    + "截图工具结果卡片会自动出缩略图。";

    private final ServerConfig config;

    private final List<Fiber> fibers = new ArrayList<Fiber>();

    private final CountDownLatch stopped = new CountDownLatch(1);

    /** 流式轮次的内存态事件中心：把后台执行与单条 HTTP SSE 连接解耦，支持刷新续接 */
    private final RunStreamHub runHub = new RunStreamHub(HttpCodec.JSON);

    private final ChatHttpHandler chatHandler;

    private final WorkspaceHttpHandler workspaceHandler;

    private Context ctx;

    private HttpServer http;

    private LlmClient llm;

    /** 自建的可热更新模型客户端（纯内存持有 API Key）；外部注入自定义 LlmClient 时为 null */
    private ReloadableLlmClient managedLlm;

    /** 只关闭自己创建的模型客户端；外部注入的由宿主负责 */
    private boolean ownsLlm;

    /**
     * 执行审批板；{@code null} 表示不人审（只白名单）。
     * {@link #close()} 先把它关掉，把挂在 worker 线程上等审批的请求全部放掉。
     */
    private ApprovalBoard approvals;

    /** 本次启动最终解析出的 SQLite 记忆库路径（已确保父目录存在） */
    private Path memoryPath;

    /** 是否因检测到历史遗留而沿用了工作区内的 {@code <root>/memory.db} */
    private boolean legacyMemoryInWorkspace;

    private boolean closed;

    public AgentServer(ServerConfig config) {
        if (config == null) {
            throw new IllegalArgumentException("config is required");
        }
        this.config = config;
        this.chatHandler = new ChatHttpHandler(config, this::sessions, runHub, this::isAuthReady);
        this.workspaceHandler = new WorkspaceHttpHandler(this::filesystem);
    }

    // ---------- 生命周期 ----------

    /**
     * 装配全部能力并开始监听。失败时自行回滚，不留下半启动的进程。
     *
     * @return this，便于链式调用
     */
    public AgentServer start() throws Exception {
        final Path root = config.root().toAbsolutePath().normalize();
        final Path skillsDir = config.skillsDir() == null
                ? root.resolve("skills") : config.skillsDir().toAbsolutePath().normalize();
        Files.createDirectories(root);
        Files.createDirectories(skillsDir);
        final Path realRoot = root.toRealPath();
        if (config.initializer() != null) {
            config.initializer().init(root, skillsDir);
        }
        MemoryStorePolicy.Resolution memoryResolution =
                MemoryStorePolicy.resolve(realRoot, config.memory());
        this.memoryPath = memoryResolution.path;
        this.legacyMemoryInWorkspace = memoryResolution.legacyInWorkspace;

        try {
            ctx = Context.root();
            ownsLlm = config.llm() == null;
            if (ownsLlm) {
                managedLlm = new ReloadableLlmClient(config.baseUrl(), config.apiKey(),
                        config.model(), config.maxTokens());
                llm = managedLlm;
            } else {
                managedLlm = null;
                llm = config.llm();
            }

            fibers.add(ctx.registry.use(FileSystemPlugin.INSTANCE,
                    Maps.of("root", root.toString(), "approval", approval(this.memoryPath)))
                    .await().join());
            fibers.add(ctx.registry.use(SkillPlugin.INSTANCE,
                    Maps.of("root", skillsDir.toString())).await().join());
            fibers.add(ctx.registry.use(SqlitePlugin.INSTANCE,
                    Maps.of("url", "jdbc:sqlite:" + this.memoryPath))
                    .await().join());
            fibers.add(ctx.registry.use(MemoryPlugin.INSTANCE, Maps.of()).await().join());
            final SystemProvider system = () -> {
                SkillService current = ctx.get("skills");
                String section = current == null ? "" : current.systemSection();
                String base = config.system() == null ? BASE_SYSTEM : config.system();
                return section.isEmpty() ? base : base + "\n\n" + section;
            };
            fibers.add(ctx.registry.use(AgentKitPlugin.INSTANCE,
                    Maps.of("llm", llm, "maxSteps", config.maxSteps(), "system", system,
                            "statsEnabled", config.debug(),
                            "compaction", config.compaction()))
                    .await().join());
            fibers.add(ctx.registry.use(HttpKitPlugin.INSTANCE,
                    Maps.of("policy", config.httpPolicy(),
                            "timeoutMs", config.httpTimeoutMs(),
                            "maxResponseBytes", config.httpMaxResponseBytes()))
                    .await().join());
            if (config.execApprove()) {
                approvals = new ApprovalBoard(config.execApproveTimeoutMs());
            }
            fibers.add(ctx.registry.use(ShellKitPlugin.INSTANCE,
                    Maps.of("root", root.toString(),
                            "policy", config.execPolicy(),
                            "approval", approvals,
                            "interpreter", config.execInterpreter(),
                            "timeoutMs", config.execTimeoutMs()))
                    .await().join());
            if (config.cdpBrowser()) {
                fibers.add(ctx.registry.use(CdpBrowserPlugin.INSTANCE, Maps.of(
                        "policy", config.browserPolicy(),
                        "screenshotDir", root.resolve("screenshots").toString(),
                        "headless", config.cdpHeadless(),
                        "chrome", config.cdpChrome(),
                        "remote", config.cdpRemote(),
                        "timeoutMs", config.browserTimeoutMs())).await().join());
                fibers.add(ctx.registry.use(CdpTools.INSTANCE, Maps.of()).await().join());
            }
            for (Tool tool : config.tools()) {
                fibers.add(ctx.registry.use(new ToolComponent(tool), Maps.of()).await().join());
            }

            http = HttpServer.create(new InetSocketAddress(config.host(), config.port()), 0);
            http.createContext("/", workspaceHandler::handleIndex);
            http.createContext("/vendor", workspaceHandler::handleVendor);
            http.createContext("/files", workspaceHandler::handleFiles);
            http.createContext("/reveal", workspaceHandler::handleReveal);
            http.createContext("/media", workspaceHandler::handleMedia);
            http.createContext("/health", this::handleHealth);
            http.createContext("/auth", this::handleAuth);
            http.createContext("/approvals", this::handleApprovals);
            http.createContext("/chat", chatHandler::handleChat);
            http.createContext("/stream", chatHandler::handleStream);
            http.createContext("/reset", chatHandler::handleReset);
            http.createContext("/stop", chatHandler::handleStop);
            http.createContext("/history", chatHandler::handleHistory);
            http.createContext("/sessions", chatHandler::handleSessions);
            http.setExecutor(Executors.newFixedThreadPool(HTTP_THREADS, r -> {
                Thread thread = new Thread(r, "agent-server-http");
                thread.setDaemon(true);
                return thread;
            }));
            http.start();
            return this;
        } catch (Exception e) {
            close();
            throw e;
        }
    }

    /** 实际监听端口；配置为 0 时由系统分配，这里给真实值 */
    public int port() {
        return http == null ? config.port() : http.getAddress().getPort();
    }

    /** 实际使用的 SQLite 记忆库绝对路径（{@link #start()} 后有效） */
    public Path memoryPath() {
        return memoryPath;
    }

    /** 装配后的根上下文，供宿主按需扩展（此时全部服务已 ACTIVE） */
    public Context context() {
        return ctx;
    }

    /** 阻塞到 {@link #close()} 被调用 */
    public void await() throws InterruptedException {
        stopped.await();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (approvals != null) {
            approvals.close();
        }
        runHub.closeAll();
        if (http != null) {
            http.stop(0);
        }
        for (Fiber fiber : fibers) {
            fiber.dispose();
        }
        fibers.clear();
        if (ctx != null) {
            ctx.scheduler.awaitIdle();
            ctx.scheduler.shutdown();
        }
        if (ownsLlm && llm instanceof Disposable) {
            ((Disposable) llm).dispose();
        }
        stopped.countDown();
    }

    /** 计算默认外部记忆库路径：{@code ~/.cordis/workspaces/<sanitizedName>-<sha256前8位>/memory.db} */
    public static Path defaultExternalMemoryPath(Path realRoot) {
        return MemoryStorePolicy.defaultExternalPath(realRoot);
    }

    // ---------- 管理面 HTTP（/health & /approvals） ----------

    private void handleHealth(HttpExchange exchange) {
        try {
            ObjectNode body = HttpCodec.JSON.createObjectNode();
            body.put("status", "ok");
            body.put("model", activeModelName());
            body.put("baseUrl", activeBaseUrl());
            body.put("authReady", isAuthReady());
            body.put("authConfigurable", isAuthConfigurable());
            body.put("root", config.root().toAbsolutePath().toString());
            body.put("memory", memoryPath == null ? "" : memoryPath.toString());
            body.put("skills", skillCount());
            body.put("sessions", sessions().countSync());
            body.put("active", sessions().active());
            body.put("maxSteps", config.maxSteps());
            body.put("maxTokens", config.maxTokens());
            body.put("debug", config.debug());
            CompactionPolicy compaction = config.compaction();
            body.put("compact", compaction.enabled() ? "enabled" : "disabled");
            if (compaction.enabled()) {
                body.put("compactKeepHead", compaction.keepHeadTurns);
                body.put("compactKeepTail", compaction.keepTailTurns);
                body.put("compactTriggerTurns", compaction.triggerTurns);
                body.put("compactTriggerChars", compaction.triggerChars);
            }
            body.put("write", config.approval() != null ? "custom"
                    : (config.allowWrite() ? "allowed" : "denied"));
            HttpAccessPolicy httpPolicy = config.httpPolicy();
            body.put("http", httpPolicy == null ? "disabled" : "enabled");
            if (httpPolicy != null) {
                body.put("httpScope", config.httpDenyAll() ? "deny-all"
                        : (httpPolicy.open() ? "all" : "allowlist"));
            }
            CdpBrowserService cdp = ctx == null ? null : ctx.get("cdp.browser");
            body.put("cdpBrowser", cdp == null ? "disabled" : "enabled");
            if (cdp != null) {
                HttpAccessPolicy cdpPolicy = config.browserPolicy();
                body.put("cdpScope", config.browserDenyAll() ? "deny-all"
                        : (cdpPolicy.open() ? "all" : "allowlist"));
                body.put("cdpPages", cdp.pageCount());
                body.put("cdpMode", cdp.isRemote() ? "remote" : "local");
                if (cdp.isRemote()) {
                    body.put("cdpRemote", cdp.remoteEndpoint());
                }
                body.put("cdpConnected", cdp.isStarted());
            }
            ShellService shell = ctx == null ? null : ctx.get("shell");
            body.put("exec", shell == null ? "disabled" : "enabled");
            if (shell != null) {
                body.put("execScope", shell.policy().open() ? "all" : "allowlist");
                body.put("execTree", shell.canKillProcessTree());
                ArrayNode allow = body.putArray("execAllow");
                for (String program : config.execAllowlist()) {
                    allow.add(program);
                }
                body.put("execApprove", approvals == null ? "none" : "web");
                if (approvals != null) {
                    body.put("execApproveTimeoutMs", approvals.timeoutMs());
                    body.put("execPending", approvals.pendingCount());
                }
            }
            ArrayNode names = body.putArray("tools");
            for (Tool tool : visibleTools()) {
                names.add(tool.name());
            }
            HttpCodec.writeJson(exchange, 200, HttpCodec.JSON.writeValueAsBytes(body));
        } catch (Exception e) {
            LOG.warn("health failed", e);
            HttpCodec.writeError(exchange, 500, HttpCodec.messageOf(e));
        }
    }

    /**
     * 运行期配置/切换模型凭证：{@code POST {"apiKey":"...","baseUrl":"可选","model":"可选"}}。
     * 先发送 {@code max_tokens=1} 的最小请求实测校验，通过后仅写入进程内存（绝不落盘、绝不回显 Key）。
     */
    private void handleAuth(HttpExchange exchange) {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            HttpCodec.writeError(exchange, 405, "use POST");
            return;
        }
        if (managedLlm == null) {
            HttpCodec.writeError(exchange, 400,
                    "当前服务使用外部注入的模型客户端，不支持在控制台修改");
            return;
        }
        long startNs = System.nanoTime();
        String targetUrl = "";
        String targetModel = "";
        try {
            JsonNode request = HttpCodec.JSON.readTree(HttpCodec.readBody(exchange));
            String apiKey = HttpCodec.text(request, "apiKey");
            String baseUrl = HttpCodec.text(request, "baseUrl");
            String model = HttpCodec.text(request, "model");
            targetUrl = baseUrl.isEmpty() ? managedLlm.baseUrl() : baseUrl;
            targetModel = model.isEmpty() ? managedLlm.model() : model;
            managedLlm.configureAndVerify(apiKey, baseUrl, model);
            ObjectNode body = HttpCodec.JSON.createObjectNode();
            body.put("ok", true);
            body.put("authReady", true);
            body.put("model", managedLlm.model());
            body.put("baseUrl", managedLlm.baseUrl());
            HttpCodec.writeJson(exchange, 200, HttpCodec.JSON.writeValueAsBytes(body));
        } catch (IllegalArgumentException e) {
            HttpCodec.writeError(exchange, 400, HttpCodec.messageOf(e));
        } catch (IOException e) {
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            LOG.warn("model auth verification failed (baseUrl={}, model={}, {}ms): {}",
                    targetUrl, targetModel, elapsedMs, HttpCodec.messageOf(e));
            HttpCodec.writeError(exchange, 401, "校验失败：" + HttpCodec.messageOf(e));
        } catch (Exception e) {
            LOG.warn("auth update failed", e);
            HttpCodec.writeError(exchange, 500, HttpCodec.messageOf(e));
        }
    }

    /** 执行审批：{@code GET} 列出待审请求，{@code POST {id, allow}} 给出结论 */
    private void handleApprovals(HttpExchange exchange) throws IOException {
        if (approvals == null) {
            HttpCodec.writeError(exchange, 400, "exec approval is off (start with --exec-approve"
                    + " plus at least one --allow-exec)");
            return;
        }
        try {
            String method = exchange.getRequestMethod();
            if ("GET".equalsIgnoreCase(method)) {
                ObjectNode body = HttpCodec.JSON.createObjectNode();
                body.put("timeoutMs", approvals.timeoutMs());
                long now = System.currentTimeMillis();
                ArrayNode items = body.putArray("pending");
                for (ApprovalBoard.Pending pending : approvals.pending()) {
                    ObjectNode item = items.addObject();
                    item.put("id", pending.id);
                    item.put("program", pending.program);
                    item.put("command", pending.command);
                    item.put("cwd", pending.cwd.isEmpty() ? "." : pending.cwd);
                    item.put("requestedAt", pending.requestedAt);
                    item.put("waitedMs", now - pending.requestedAt);
                    ArrayNode argv = item.putArray("argv");
                    for (String arg : pending.argv) {
                        argv.add(arg);
                    }
                }
                HttpCodec.writeJson(exchange, 200, HttpCodec.JSON.writeValueAsBytes(body));
                return;
            }
            if (!"POST".equalsIgnoreCase(method)) {
                HttpCodec.writeError(exchange, 405, "use GET or POST");
                return;
            }
            JsonNode request = HttpCodec.JSON.readTree(HttpCodec.readBody(exchange));
            String id = HttpCodec.text(request, "id");
            if (id.isEmpty()) {
                HttpCodec.writeError(exchange, 400, "missing \"id\"");
                return;
            }
            if (!request.has("allow")) {
                HttpCodec.writeError(exchange, 400, "missing \"allow\"");
                return;
            }
            boolean allow = request.path("allow").asBoolean(false);
            if (!approvals.decide(id, allow)) {
                HttpCodec.writeError(exchange, 404, "no pending approval: " + id);
                return;
            }
            ObjectNode body = HttpCodec.JSON.createObjectNode();
            body.put("ok", true);
            body.put("id", id);
            body.put("allow", allow);
            HttpCodec.writeJson(exchange, 200, HttpCodec.JSON.writeValueAsBytes(body));
        } catch (Exception e) {
            LOG.warn("approvals failed", e);
            HttpCodec.writeError(exchange, 500, HttpCodec.messageOf(e));
        }
    }

    // ---------- 内部装配与包内视图 ----------

    ServerConfig config() {
        return config;
    }

    boolean isAuthReady() {
        return managedLlm == null || managedLlm.isReady();
    }

    boolean isAuthConfigurable() {
        return managedLlm != null;
    }

    String activeModelName() {
        return managedLlm != null ? managedLlm.model() : config.modelName();
    }

    String activeBaseUrl() {
        return managedLlm != null ? managedLlm.baseUrl()
                : (config.baseUrl() == null ? "" : config.baseUrl());
    }

    boolean legacyMemoryInWorkspace() {
        return legacyMemoryInWorkspace;
    }

    ApprovalBoard approvals() {
        return approvals;
    }

    SessionService sessions() {
        SessionService service = ctx == null ? null : ctx.get("sessions");
        if (service == null) {
            throw new IllegalStateException("sessions service is not ready");
        }
        return service;
    }

    FileSystemService filesystem() {
        return ctx == null ? null : ctx.get("filesystem");
    }

    List<Tool> visibleTools() {
        ToolService tools = ctx == null ? null : ctx.get("agent.tools");
        return tools == null ? new ArrayList<Tool>() : tools.snapshot();
    }

    int skillCount() {
        SkillService skills = ctx == null ? null : ctx.get("skills");
        return skills == null ? 0 : skills.list().size();
    }

    private ApprovalGate approval(Path resolvedMemoryPath) {
        ApprovalGate base = config.approval() != null
                ? config.approval()
                : (config.allowWrite() ? request -> true : ApprovalGate.denyAll());
        return MemoryStorePolicy.protectMemory(base, resolvedMemoryPath);
    }

    // ---------- 命令行入口 ----------

    public static void main(String[] args) throws Exception {
        ServerConfig config;
        try {
            config = ServerConfig.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println("[agent-server] " + e.getMessage());
            System.err.println("[agent-server] 用 --help 看用法");
            System.exit(2);
            return;
        }
        if (config.help()) {
            ServerConsole.printUsage();
            return;
        }
        final AgentServer server = new AgentServer(config);
        try {
            server.start();
        } catch (Exception e) {
            System.err.println("[agent-server] 启动失败：" + HttpCodec.messageOf(e));
            System.exit(1);
            return;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(server::close,
                "agent-server-shutdown"));
        ServerConsole.printBanner(server);
        server.await();
    }

}
