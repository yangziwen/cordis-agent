package cordis.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cordis.agent.AgentCall;
import cordis.agent.AgentListener;
import cordis.agent.AgentPlugin;
import cordis.agent.AgentResult;
import cordis.agent.CompactionPolicy;
import cordis.agent.CompactionResult;
import cordis.agent.LlmClient;
import cordis.agent.LlmMessage;
import cordis.agent.MemoryPlugin;
import cordis.agent.SessionInfo;
import cordis.agent.SessionService;
import cordis.agent.kit.AgentKitPlugin;
import cordis.agent.kit.HttpKitPlugin;
import cordis.agent.kit.ShellKitPlugin;
import cordis.agent.SystemProvider;
import cordis.agent.Tool;
import cordis.agent.ToolComponent;
import cordis.agent.ToolService;
import cordis.agent.browser.cdp.CdpTools;
import cordis.agent.llm.OpenAiLlmClient;
import cordis.browser.cdp.CdpBrowserPlugin;
import cordis.browser.cdp.CdpBrowserService;
import cordis.core.Context;
import cordis.core.Disposable;
import cordis.core.Fiber;
import cordis.fs.ApprovalGate;
import cordis.fs.FileEntry;
import cordis.fs.FileSystemPlugin;
import cordis.fs.FileSystemService;
import cordis.http.HttpAccessPolicy;
import cordis.skill.SkillPlugin;
import cordis.skill.SkillService;
import cordis.shell.ApprovalBoard;
import cordis.shell.CommandPolicy;
import cordis.shell.ShellService;
import cordis.sqlite.SqlitePlugin;
import cordis.util.Maps;

/**
 * 可独立运行的 agent 服务：一个进程装好 fs + skills + agent 三块能力，
 * 用 HTTP 暴露对话接口。配套控制台客户端见 {@link AgentCli}。
 *
 * <pre>
 *   export CORDIS_JAVA_APP_ID=xxx
 *   export CORDIS_JAVA_BASE_URL=<OpenAI 兼容网关地址>
 *   java -cp target/classes:$(cat /tmp/cp.txt) cordis.app.AgentServer
 *   java -cp target/classes:$(cat /tmp/cp.txt) cordis.app.AgentServer --port 9000 \
 *        --root ~/agent-ws --allow-write
 *
 *   # 另一个终端
 *   java -cp target/classes:$(cat /tmp/cp.txt) cordis.app.AgentCli
 * </pre>
 *
 * <h3>接口</h3>
 *
 * <ul>
 *   <li>{@code GET /health} → 模型、记忆文件、可见工具、技能数、写入策略、会话数</li>
 *   <li>{@code POST /chat} {"session":"可选","message":"...","stream":false} →
 *       {"session","answer","stopReason","steps","toolCalls","elapsedMs","events"}</li>
 *   <li>{@code POST /chat} 加 {@code "stream":true}（或请求头
 *       {@code Accept: text/event-stream}）→ 逐帧
 *       {@code data: {type:step|delta|tool_start|tool|final|error,...}}</li>
 *   <li>{@code GET /stream?session=<id>[&runId=<runId>]} → 断线续接正在运行的 SSE
 *       流（先重放已缓冲事件，再实时续传；无活跃轮次时返回 204）</li>
 *   <li>{@code POST /reset} {"session":"..."} → 删除该会话的库内历史</li>
 *   <li>{@code POST /stop} {"session":"..."} → 打断该会话正在跑的一轮
 *       （{@code stopping:false} 表示当时没有在跑）；被打断的请求以
 *       {@code stopReason:CANCELLED} 收尾</li>
 *   <li>{@code POST /history} {"session":"..."} → 该会话的问答主干
 *       （qa=1：用户问题与模型终答；工具过程只存档、不在此返回；若当前有轮次在跑，
 *       同步返回 {@code running:true}、{@code runId} 与 {@code activeMessage}）</li>
 * </ul>
 *
 * <h3>记忆与重启延续</h3>
 *
 * <p>会话历史持久化在 SQLite（默认按工作区真实路径隔离在
 * {@code ~/.cordis/workspaces/<目录名>-<8位hash>/memory.db}，脱离工作区防止模型
 * 误删；老工作区若已存在 {@code <root>/memory.db} 则自动沿用；也可用
 * {@code --memory <path>} 或环境变量 {@code CORDIS_JAVA_MEMORY} 显式指定）。
 * <b>会话由客户端传的 session 字符串识别</b>：重启后传同一个 session id，/chat
 * 会先从库里加载<b>问答主干</b>（qa=1：用户问题与模型终答）再接着跑；工具调用的
 * 原始过程（网页全文、文件内容）仍然全文落库存档，但<b>不随历史重发给模型</b>——
 * 长会话每轮只重发问答主干，token 负担不随轮次滚雪球。不传 session 则新开
 * 一个随机会话。读写都经 {@link SessionService}（每轮从库里加载问答主干，
 * 不设常驻内存缓存），服务重启也不丢历史。
 *
 * <h3>并发模型</h3>
 *
 * <p>"读历史 → 跑 loop → 落库"整轮都在 {@link SessionService} 的会话锁内：
 * 同一会话的请求串行（否则后一轮看不见前一轮，两轮还可能同时改同一个文件），
 * 不同会话真并发。过程事件走 {@link AgentListener}，随本次 run 走，天然按次
 * 隔离，不需要全局串行。
 *
 * <h3>网络访问</h3>
 *
 * <p>HTTP 工具由独立开关 {@code --enable-http} 控制：<b>不写就不装</b>
 * （模型看不到 {@code http_get} / {@code http_post}）。装了之后能访问哪些主机由
 * 白名单 {@code --allow-host}（可重复）决定，缺省是 deny-all——工具在，但任何请求
 * 都被拒（{@code /health} 的 {@code httpScope} 写 {@code deny-all}）；
 * {@link HttpAccessPolicy} 对<b>每一跳重定向</b>重新校验，堵住「白名单地址 302
 * 到内网」这条路。单独写 {@code --allow-host} 只提供白名单（浏览器 / CDP 复用），
 * 不会装配 HTTP 工具。
 *
 * <p>{@code --allow-host '*'} 意为放行<b>全部主机</b>（仍只限 http/https），
 * 只用于本地调试：此时 {@code /health} 的 {@code httpScope} 会是 {@code all}，
 * banner 也会明确提示。
 *
 * <h3>浏览器（纯 CDP 引擎）</h3>
 *
 * <p>同样<b>默认不装</b>：{@code --enable-cdp} 才挂上 {@code cdp_*} 八个工具
 * （open / snapshot / click / type / press / wait / screenshot / close），直接通过
 * OkHttp WebSocket 讲 Chrome DevTools Protocol，无需 node。使用本机 Chrome/Chromium/Edge
 * 或 {@code --cdp-chrome <path>} 指定可执行文件；也可以用
 * {@code --cdp-remote <http://host:9222>} 连到外部已运行的浏览器（主镜像不用带浏览器）。
 *
 * <p>导航闸门复用 {@link HttpAccessPolicy}，所以 {@code --allow-host} 写一遍就对 http 与
 * 浏览器同时生效；没给 {@code --allow-host} 时策略是 deny-all：工具在，但任何导航都被拒——
 * {@code /health} 的 {@code cdpScope} 会写 {@code deny-all}，banner 也会点明。
 *
 * <h3>命令执行</h3>
 *
 * <p>这是本服务里唯一能写到工作区<b>之外</b>的能力，所以同样<b>默认不装</b>：
 * 只有 {@code --allow-exec <program>}（可重复）把程序名加进白名单，才挂上
 * {@code run_script}。模型必须先 {@code write_file} 把脚本写进工作区再执行它——
 * 脚本因此是一个可读、可 diff 的工件；{@code -c} 这类内联代码在能力层就被拒，
 * 白名单里的名字只决定"哪个程序准跑"，argv 逐个传递不经过 shell。
 *
 * <p>超时默认 {@code --exec-timeout}（60s）：到点会把<b>整棵进程树</b>清理
 * （先叶子后根，TERM 再 KILL），否则 {@code sh} 拉起的 {@code python3} 会活下来
 * 继续写文件。{@code /health} 的 {@code exec} / {@code execScope} / {@code execTree}
 * 分别说明"装没装 / 白名单还是全开 / 能不能杀整棵树"。注意杀树依赖
 * {@code ProcessHandle}（JDK 9+）或可执行的 {@code ps}，两者都没有时
 * {@code execTree=false}，超时只能杀掉直接子进程。
 *
 * <h3>有意保留的边界</h3>
 *
 * <ul>
 *   <li>文本分片逐帧透传（{@code delta}），但 {@code final} 仍携带权威终答：
 *       流式期间若遇到截断/拦截会以 {@code error} 帧收尾，终答仍以流结束校验后的
 *       结果为准；</li>
 *   <li>写入默认拒绝：{@link ApprovalGate} 默认 deny-all，需显式
 *       {@code --allow-write} 或注入自定义关口——文件系统是少数「写错就真的
 *       改了用户数据」的能力，不给静默放行的默认值。</li>
 * </ul>
 *
 * <h3>扩展点</h3>
 *
 * <p>本类只负责「装配 + 协议」，不含业务工具：宿主通过
 * {@link Config#tool(Tool)} 注入自己的工具，通过
 * {@link Config#initializer(WorkspaceInitializer)} 预置工作区（模板技能、
 * 素材文件），通过 {@link Config#llm(LlmClient)} 换模型客户端。
 * 回归与自测见 {@code cordis.demo.AgentServerDemo}。
 */
public final class AgentServer implements AutoCloseable {

    /**
     * 运行期日志（请求级失败、会话级异常）。启动 banner 仍走 stdout：
     * 那是 main 面向控制台的一次性输出，不是运行期事件。
     */
    private static final Logger LOG = LoggerFactory.getLogger(AgentServer.class);

    public static final int DEFAULT_PORT = 8787;

    public static final String DEFAULT_HOST = "127.0.0.1";

    public static final String DEFAULT_BASE_URL = "https://api.deepseek.com";

    public static final String DEFAULT_MODEL = "deepseek-flash";

    public static final String ENV_APP_ID = "CORDIS_JAVA_APP_ID";

    public static final String ENV_BASE_URL = "CORDIS_JAVA_BASE_URL";

    public static final String ENV_MODEL = "CORDIS_JAVA_MODEL";

    /**
     * 单次响应的输出上限（{@code max_tokens}）。不设则不下发，由网关默认值决定。
     *
     * <p>网关默认值往往偏小：模型一次写大文件时，{@code tool_call} 的
     * arguments 会在半截被截断（{@code finish_reason=length}），框架拒绝这种
     * 半截 JSON，整轮对话因此失败。需要写大文件时把它调大（例如 8192）。
     */
    public static final String ENV_MAX_TOKENS = "CORDIS_JAVA_MAX_TOKENS";

    /** 显式指定记忆库 SQLite 路径（等价于 {@code --memory}） */
    public static final String ENV_MEMORY = "CORDIS_JAVA_MEMORY";

    /** 显式指定配置文件路径（等价于 {@code --config}） */
    public static final String ENV_CONFIG = "CORDIS_CONFIG";

    /** 默认自动发现的配置文件名（先找 {@code -Dcordis.home} 目录，再找当前目录） */
    public static final String DEFAULT_CONFIG_FILE = "cordis.config";

    /** 绿色包启动脚本传入的安装根目录属性，用于定位同级 {@code cordis.config} */
    public static final String PROP_HOME = "cordis.home";

    /** 单条工具结果在事件里的截断长度 */
    private static final int EVENT_RESULT_MAX = 300;

    /** 单个请求体上限，挡住「一条 curl 喂 500MB」这种内存事故 */
    private static final int MAX_REQUEST_BYTES = 1 << 20;

    /** /media 单文件上限：32 MB，超过按 413 拒绝，不流式 */
    private static final long MAX_MEDIA_BYTES = 32L * 1024 * 1024;

    /** 图片 MIME 白名单：只认这些扩展名，其余一律拒绝（与 nosniff 双保险） */
    private static final Map<String, String> MEDIA_TYPES = mediaTypes();

    private static Map<String, String> mediaTypes()
    {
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

    private static String mediaMime(String fileName)
    {
        int dot = fileName.lastIndexOf('.');
        String ext = dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        return MEDIA_TYPES.get(ext);
    }

    private static final int HTTP_THREADS = 16;

    /** `/reveal` 等子进程的上限：它占着一个 HTTP 线程，不能无限等 */
    private static final int REVEAL_TIMEOUT_SECONDS = 5;

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 网页控制台的 classpath 位置；页面是单文件，读到内存后不再重复读盘 */
    private static final String WEB_PAGE = "/web/index.html";

    /**
     * 页面依赖的第三方静态资源：文件名 → Content-Type。<b>白名单</b>，
     * 请求路径不参与拼 classpath 名字，所以 {@code /vendor/../application.properties}
     * 这类穿越读不到任何东西。
     */
    private static final Map<String, String> VENDOR = new LinkedHashMap<>();

    static
    {
        // markdown 渲染（UMD 构建，浏览器里直接用全局 marked）
        VENDOR.put("marked.umd.js", "application/javascript; charset=utf-8");
        // 页面图标：与文档站同一张 logo，走白名单而不是直接拼 classpath
        VENDOR.put("logo.png", "image/png");
    }

    /** CDP 引擎的 Chrome 路径（等价于 --cdp-chrome） */
    private static final String ENV_CDP_CHROME = "CORDIS_JAVA_CDP_CHROME";

    private static final String BASE_SYSTEM =
            "你可以调用工具。system 里如果有技能清单，遇到匹配的任务必须先 use_skill"
                    + " 加载该技能的正文，再严格按正文的指引操作；不得仅凭清单里的描述直接动手。"
                    + "回答用中文，简洁。"
                    + "要展示工作区里的图片（模型生成的 SVG/PNG、浏览器截图等），回答里用 Markdown"
                    + " 图片语法 ![说明](工作区相对路径) 引用，控制台会直接渲染；"
                    + "截图工具结果卡片会自动出缩略图。";

    private final Config config;

    private final List<Fiber> fibers = new ArrayList<Fiber>();

    private final CountDownLatch stopped = new CountDownLatch(1);

    /** 静态资源字节缓存：内容随 jar 版本固定，运行期不会变，读一次就够 */
    private final Map<String, byte[]> vendorBytes = new ConcurrentHashMap<>();

    /** 网页控制台字节；首次请求时从 classpath 读入，之后复用 */
    private volatile byte[] webBytes;

    /** 流式轮次的内存态事件中心：把后台执行与单条 HTTP SSE 连接解耦，支持刷新续接 */
    private final RunStreamHub runHub = new RunStreamHub(JSON);

    private Context ctx;

    private HttpServer http;

    private LlmClient llm;

    /** 只关闭自己创建的模型客户端；外部注入的由宿主负责 */
    private boolean ownsLlm;

    /**
     * 执行审批板；{@code null} 表示不人审（只白名单）。
     *
     * <p>生命周期跟 server 走：{@link #close()} 先把它关掉，把挂在 worker 线程上
     * 等审批的请求全部放掉，否则关服要等满审批超时。
     */
    private ApprovalBoard approvals;

    /** 本次启动最终解析出的 SQLite 记忆库路径（已确保父目录存在） */
    private Path memoryPath;

    /** 是否因检测到历史遗留而沿用了工作区内的 {@code <root>/memory.db} */
    private boolean legacyMemoryInWorkspace;

    private boolean closed;

    public AgentServer(Config config) {
        if (config == null) {
            throw new IllegalArgumentException("config is required");
        }
        this.config = config;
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
        this.memoryPath = resolveMemoryPath(realRoot, config.memory());

        try {
            ctx = Context.root();
            ownsLlm = config.llm() == null;
            llm = ownsLlm ? createLlm(config) : config.llm();

            fibers.add(ctx.registry.use(FileSystemPlugin.INSTANCE,
                    Maps.of("root", root.toString(), "approval", approval(this.memoryPath)))
                    .await().join());
            fibers.add(ctx.registry.use(SkillPlugin.INSTANCE,
                    Maps.of("root", skillsDir.toString())).await().join());
            // 记忆落地：默认脱离工作区放在 ~/.cordis/workspaces/<name>-<hash>/memory.db，
            // 也可通过 --memory 自定义；即使落在工作区内也有写删硬保护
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
            // 核心套装：agent + 会话层 + 文件工具 + 技能工具，一次装齐。
            // 「什么算一个能跑的 agent」这条知识收在 kit 里，宿主不再逐根装配
            fibers.add(ctx.registry.use(AgentKitPlugin.INSTANCE,
                    Maps.of("llm", llm, "maxSteps", config.maxSteps(), "system", system,
                            "statsEnabled", config.debug(),
                            "compaction", config.compaction()))
                    .await().join());
            // http 能力：policy 为空时 kit 自己空转——模型看不到出网工具，
            // 也省掉两个 function 定义在 system 里的预算
            fibers.add(ctx.registry.use(HttpKitPlugin.INSTANCE,
                    Maps.of("policy", config.httpPolicy(),
                            "timeoutMs", config.httpTimeoutMs(),
                            "maxResponseBytes", config.httpMaxResponseBytes()))
                    .await().join());
            // 命令执行：policy 为空时 kit 自己空转——模型看不到 run_script。
            // 沙箱边界就是工作区根，与 fs 工具同一个目录
            // 人审：把“这一次准不准跑”挂到网页控制台上（--exec-approve）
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
            // 浏览器（纯 CDP 直连 Chrome）：只在显式 --enable-cdp 下装；
            // 导航闸门与 http 工具共用 --allow-host，一套白名单管两种出网方式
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
            // 根上下文兜住所有未匹配路径，handleIndex 只认 "/" 与 "/index.html"
            http.createContext("/", this::handleIndex);
            http.createContext("/health", this::handleHealth);
            http.createContext("/chat", this::handleChat);
            http.createContext("/stream", this::handleStream);
            http.createContext("/reset", this::handleReset);
            http.createContext("/stop", this::handleStop);
            http.createContext("/history", this::handleHistory);
            http.createContext("/sessions", this::handleSessions);
            http.createContext("/files", this::handleFiles);
            http.createContext("/approvals", this::handleApprovals);
            http.createContext("/reveal", this::handleReveal);
            http.createContext("/media", this::handleMedia);
            http.createContext("/vendor", this::handleVendor);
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
            // 先放掉挂起的执行请求：worker 线程还卡在等审批，不唤醒就要等到超时
            approvals.close();
        }
        // 唤醒并关闭所有挂在 /chat 或 /stream 上的 SSE 订阅方，避免关服卡住 HTTP 线程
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

    // ---------- HTTP ----------

    /**
     * 网页控制台入口：和 API 同源，页面直接用相对路径打 /chat、/health，
     * 因此不需要给静态服务单独配 CORS，也不需要前端构建链路。
     *
     * <p>根上下文会兜住全部未匹配路径，所以这里必须自己收敛：
     * 只要 {@code /} 与 {@code /index.html}，其余回 404，免得随便一个
     * 路径都吐 HTML（扫路径的工具容易误判成站点）。
     */
    private void handleIndex(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (!"/".equals(path) && !"/index.html".equals(path))
        {
            writeError(exchange, 404, "no such resource: " + path);
            return;
        }
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod()))
        {
            writeError(exchange, 405, "use GET");
            return;
        }
        byte[] page = webPage();
        if (page == null)
        {
            writeError(exchange, 500, "classpath resource " + WEB_PAGE + " is missing");
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.sendResponseHeaders(200, page.length);
        try (OutputStream out = exchange.getResponseBody())
        {
            out.write(page);
        }
    }

    /** 读页面字节；为空说明打包时漏了资源，返回 null 让调用方回 500 而不是空页面 */
    private byte[] webPage() {
        byte[] cached = webBytes;
        if (cached != null)
        {
            return cached;
        }
        InputStream in = AgentServer.class.getResourceAsStream(WEB_PAGE);
        if (in == null)
        {
            LOG.warn("web page missing: {}", WEB_PAGE);
            return null;
        }
        try (InputStream stream = in)
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = stream.read(buffer)) > 0)
            {
                out.write(buffer, 0, read);
            }
            webBytes = out.toByteArray();
            return webBytes;
        } catch (Exception e)
        {
            LOG.warn("web page unreadable: {}", WEB_PAGE, e);
            return null;
        }
    }

    /**
     * 页面用的第三方静态资源，例如 {@code /vendor/marked.umd.js}。
     *
     * <p>名字必须命中 {@link #VENDOR} 白名单：请求路径只用来查表，不参与拼
     * classpath 位置，所以不存在穿越。缓存一天——内容跟着 jar 版本走，
     * 不会在运行期变，回 304 之外的额外协商也没必要。
     */
    private void handleVendor(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod()))
        {
            writeError(exchange, 405, "use GET");
            return;
        }
        String path = exchange.getRequestURI().getPath();
        String name = path.substring("/vendor/".length());
        String type = VENDOR.get(name);
        if (type == null)
        {
            writeError(exchange, 404, "no such asset: " + name);
            return;
        }
        byte[] body = vendorBytes(name);
        if (body == null)
        {
            writeError(exchange, 500, "classpath resource /web/vendor/" + name + " is missing");
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.getResponseHeaders().set("Cache-Control", "public, max-age=86400");
        // 不走 write()：那个助手固定设 application/json，静态脚本不能套
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody())
        {
            out.write(body);
        }
    }

    /** 读静态资源字节并缓存；缺失返回 null（打包漏资源时让人看见 500，而不是空脚本） */
    private byte[] vendorBytes(String name) {
        byte[] cached = vendorBytes.get(name);
        if (cached != null)
        {
            return cached;
        }
        InputStream in = AgentServer.class.getResourceAsStream("/web/vendor/" + name);
        if (in == null)
        {
            LOG.warn("vendor asset missing: /web/vendor/{}", name);
            return null;
        }
        try (InputStream stream = in)
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = stream.read(buffer)) > 0)
            {
                out.write(buffer, 0, read);
            }
            byte[] bytes = out.toByteArray();
            vendorBytes.put(name, bytes);
            return bytes;
        } catch (Exception e)
        {
            LOG.warn("vendor asset unreadable: /web/vendor/{}", name, e);
            return null;
        }
    }

    private void handleHealth(HttpExchange exchange) {
        try {
            ObjectNode body = JSON.createObjectNode();
            body.put("status", "ok");
            body.put("model", config.modelName());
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
                // 杀不杀得动整棵进程树是运行环境决定的（JDK 8 + ps 不可用就杀不到），
                // 运维排查"为什么超时后还有子进程在跑"时第一眼就该看到这个
                body.put("execTree", shell.canKillProcessTree());
                ArrayNode allow = body.putArray("execAllow");
                for (String program : config.execAllowlist()) {
                    allow.add(program);
                }
                // 人审是最容易被忘掉的开关：开了它，命令会一直等到有人点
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
            write(exchange, 200, JSON.writeValueAsBytes(body));
        } catch (Exception e) {
            LOG.warn("health failed", e);
            writeError(exchange, 500, messageOf(e));
        }
    }

    private void handleChat(HttpExchange exchange) {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            writeError(exchange, 405, "use POST");
            return;
        }
        String session = "-";
        try {
            JsonNode request = JSON.readTree(readBody(exchange));
            String message = text(request, "message");
            if (message.isEmpty()) {
                writeError(exchange, 400, "missing \"message\"");
                return;
            }
            session = text(request, "session");
            if (session.isEmpty()) {
                session = UUID.randomUUID().toString().substring(0, 8);
            }
            boolean stream = request.path("stream").asBoolean(false)
                    || acceptsEventStream(exchange);
            if (stream) {
                chatStream(exchange, message, session);
            } else {
                chatOnce(exchange, message, session);
            }
        } catch (Exception e) {
            // 客户端只能拿到 500，服务端必须留痕（带 session，否则多会话时分不清）
            LOG.warn("chat failed, session={}", session, e);
            writeError(exchange, 500, messageOf(e));
        }
    }

    private void handleReset(HttpExchange exchange) {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            writeError(exchange, 405, "use POST");
            return;
        }
        try {
            JsonNode request = JSON.readTree(readBody(exchange));
            String session = text(request, "session");
            boolean cleared = false;
            if (!session.isEmpty()) {
                cleared = sessions().resetSync(session);
                runHub.clearRecent(session);
            }
            ObjectNode body = JSON.createObjectNode();
            body.put("session", session);
            body.put("cleared", cleared);
            write(exchange, 200, JSON.writeValueAsBytes(body));
        } catch (Exception e) {
            LOG.warn("reset failed", e);
            writeError(exchange, 500, messageOf(e));
        }
    }

    /**
     * 打断某个会话正在跑的那一轮：置取消标记后立刻返回，不等 loop 退出——
     * 收尾是那条 SSE 连接自己的事。
     *
     * <p>取消粒度是<b>轮</b>不是毫秒：正在进行的模型调用与工具执行不会被砍断，
     * loop 在当前这次调用返回后的下一个轮次边界退出。这样历史永远停在
     * {@code tool_calls} 与 tool 结果配对完整的位置，落库与下一轮加载都不需要
     * 修补悬空的调用。
     *
     * <p>句柄找到了但 loop 恰好刚刚跑完：{@code dispose} 落到已结算的
     * completion 上是空操作，调用方拿到的仍是正常结果，这里照样回
     * {@code stopping:true}——「我叫停的那一刻它确实在跑」，没有说谎的必要。
     */
    private void handleStop(HttpExchange exchange) {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            writeError(exchange, 405, "use POST");
            return;
        }
        try {
            JsonNode request = JSON.readTree(readBody(exchange));
            String session = text(request, "session");
            int stopped = session.isEmpty() ? 0 : sessions().cancel(session);
            ObjectNode body = JSON.createObjectNode();
            body.put("session", session);
            body.put("stopping", stopped > 0);
            write(exchange, 200, JSON.writeValueAsBytes(body));
        } catch (Exception e) {
            LOG.warn("stop failed", e);
            writeError(exchange, 500, messageOf(e));
        }
    }

    /**
     * 断线续接端点：{@code GET /stream?session=<id>[&runId=<runId>]}。
     *
     * <p>页面刷新或切回一个仍在跑的会话时，先重放本轮已缓冲的事件（连续 {@code delta}
     * 已合并），再实时推送后续帧，直到 {@code final} / {@code error} 结束。
     * 若该会话当前已无活跃 run（且 {@code runId} 不在最近结束缓存里），返回
     * {@code 204 No Content}，提示前端直接回读 {@code /history}。
     */
    private void handleStream(HttpExchange exchange) {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            writeError(exchange, 405, "use GET");
            return;
        }
        try {
            String session = queryParam(exchange, "session").trim();
            if (session.isEmpty()) {
                writeError(exchange, 400, "missing \"session\"");
                return;
            }
            String runId = queryParam(exchange, "runId").trim();
            RunStreamHub.Run run = runHub.find(session, runId);
            if (run == null) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            serveSse(exchange, run.subscribe());
        } catch (Exception e) {
            LOG.warn("stream attach failed", e);
            writeError(exchange, 500, messageOf(e));
        }
    }

    /**
     * 回放会话的问答主干（qa=1）：用户问题与模型终答逐条返回。
     * 若该会话当前有流式轮次正在运行，则返回该轮次启动前的基线历史，
     * 并附带 {@code running:true}、{@code runId} 与 {@code activeMessage}，
     * 方便前端先铺好历史再通过 {@code GET /stream} 续接实时输出（不丢帧、不重复）。
     */
    private void handleHistory(HttpExchange exchange) {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            writeError(exchange, 405, "use POST");
            return;
        }
        String session = "-";
        try {
            JsonNode request = JSON.readTree(readBody(exchange));
            session = text(request, "session");
            RunStreamHub.Run active = session.isEmpty() ? null : runHub.current(session);
            List<LlmMessage> history;
            if (session.isEmpty()) {
                history = new ArrayList<LlmMessage>();
            } else if (active != null) {
                history = active.baseHistory();
            } else {
                history = sessions().historySync(session);
            }
            ObjectNode body = JSON.createObjectNode();
            body.put("session", session);
            body.put("count", history.size());
            ArrayNode items = body.putArray("messages");
            for (LlmMessage message : history) {
                ObjectNode item = items.addObject();
                item.put("role", message.role);
                item.put("content", message.content);
            }
            body.put("running", active != null);
            if (active != null) {
                body.put("runId", active.runId());
                body.put("activeMessage", active.userMessage());
            }
            write(exchange, 200, JSON.writeValueAsBytes(body));
        } catch (Exception e) {
            LOG.warn("history failed, session={}", session, e);
            writeError(exchange, 500, messageOf(e));
        }
    }

    /**
     * 会话列表：网页侧边栏用（id、首问标题、消息数、更新时间、运行态），最近活跃的在前。
     * 全新会话的首轮尚未落库时也会以 {@code running:true} 顶在最前，刷新页面不会消失。
     */
    private void handleSessions(HttpExchange exchange) {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod()))
        {
            writeError(exchange, 405, "use GET");
            return;
        }
        try
        {
            List<SessionInfo> all = sessions().listSync();
            List<RunStreamHub.Run> activeRuns = runHub.activeSnapshot();
            Set<String> persistedIds = new HashSet<String>();
            for (SessionInfo info : all)
            {
                persistedIds.add(info.id);
            }
            Set<String> runningIds = new HashSet<String>();
            for (RunStreamHub.Run run : activeRuns)
            {
                runningIds.add(run.session());
            }
            ObjectNode body = JSON.createObjectNode();
            ArrayNode items = body.putArray("sessions");
            Set<String> seen = new HashSet<String>();
            for (RunStreamHub.Run run : activeRuns)
            {
                if (!persistedIds.contains(run.session()) && seen.add(run.session()))
                {
                    ObjectNode item = items.addObject();
                    item.put("id", run.session());
                    item.put("title", sessionTitle(run.userMessage()));
                    item.put("createdAt", run.startedAt());
                    item.put("updatedAt", run.startedAt());
                    item.put("messages", 0);
                    item.put("running", true);
                }
            }
            for (SessionInfo info : all)
            {
                if (!seen.add(info.id))
                {
                    continue;
                }
                ObjectNode item = items.addObject();
                item.put("id", info.id);
                item.put("title", info.title);
                item.put("createdAt", info.createdAt);
                item.put("updatedAt", info.updatedAt);
                item.put("messages", info.messageCount);
                item.put("running", runningIds.contains(info.id));
            }
            body.put("count", items.size());
            write(exchange, 200, JSON.writeValueAsBytes(body));
        } catch (Exception e)
        {
            LOG.warn("sessions failed", e);
            writeError(exchange, 500, messageOf(e));
        }
    }

    /**
     * 执行审批：{@code GET} 列出待审请求，{@code POST {id, allow}} 给出结论。
     *
     * <p>为什么是轮询而不是 SSE：待审请求由能力层在 worker 线程上挂起，与
     * 某一次 {@code /chat} 的 SSE 流没有天然绑定（同一轮里可能连着请示两次，
     * 也可能由 CLI 或定时任务触发）。把审批当成一个独立资源，能力层与传输层
     * 都不必为对方改造。
     *
     * <p>未开启 {@code --exec-approve} 时返回 400：端点存在但明确告诉你
     * "没人会来审批"，比 404 更容易排查。
     */
    private void handleApprovals(HttpExchange exchange)
            throws IOException {
        if (approvals == null) {
            writeError(exchange, 400, "exec approval is off (start with --exec-approve"
                    + " plus at least one --allow-exec)");
            return;
        }
        try {
            String method = exchange.getRequestMethod();
            if ("GET".equalsIgnoreCase(method)) {
                ObjectNode body = JSON.createObjectNode();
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
                write(exchange, 200, JSON.writeValueAsBytes(body));
                return;
            }
            if (!"POST".equalsIgnoreCase(method)) {
                writeError(exchange, 405, "use GET or POST");
                return;
            }
            JsonNode request = JSON.readTree(readBody(exchange));
            String id = text(request, "id");
            if (id.isEmpty()) {
                writeError(exchange, 400, "missing \"id\"");
                return;
            }
            if (!request.has("allow")) {
                writeError(exchange, 400, "missing \"allow\"");
                return;
            }
            boolean allow = request.path("allow").asBoolean(false);
            if (!approvals.decide(id, allow)) {
                // 重复点击、或请求已经超时:不算错误,但要让调用方知道这个决议没生效
                writeError(exchange, 404, "no pending approval: " + id);
                return;
            }
            ObjectNode body = JSON.createObjectNode();
            body.put("ok", true);
            body.put("id", id);
            body.put("allow", allow);
            write(exchange, 200, JSON.writeValueAsBytes(body));
        } catch (Exception e) {
            LOG.warn("approvals failed", e);
            writeError(exchange, 500, messageOf(e));
        }
    }

    /**
     * 工作区目录树的数据源：网页右栏展开一层就请求一次，<b>不递归</b>。
     *
     * <p>走 {@link FileSystemService#listSync} 而不是自己扫盘，是为了让页面看到的
     * 范围与 agent 能碰到的范围完全一致——沙箱越界只接受相对工作区根的路径，
     * 条目上限、排序也复用同一套实现。右栏若另写一套列目录逻辑，很容易出现
     * “树里有、模型读不到”的错觉。
     *
     * <p>路径用 query 传（{@code /files?path=素材}），空或 {@code .} 表示工作区根。
     */
    private void handleFiles(HttpExchange exchange)
    {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod()))
        {
            writeError(exchange, 405, "use GET");
            return;
        }
        try
        {
            FileSystemService fs = ctx == null ? null : ctx.get("filesystem");
            if (fs == null)
            {
                writeError(exchange, 400, "filesystem is not enabled");
                return;
            }
            String path = queryParam(exchange, "path");
            if (path.isEmpty())
            {
                path = ".";
            }
            List<FileEntry> entries = fs.listSync(path);
            ObjectNode body = JSON.createObjectNode();
            body.put("path", path);
            ArrayNode items = body.putArray("entries");
            for (FileEntry entry : entries)
            {
                ObjectNode item = items.addObject();
                item.put("name", entry.name);
                item.put("type", entry.directory ? "dir" : "file");
                item.put("sizeBytes", entry.sizeBytes);
            }
            write(exchange, 200, JSON.writeValueAsBytes(body));
        } catch (IllegalArgumentException e)
        {
            // 点到一个刚被删掉/越界的目录是正常操作，不该刷 WARN
            writeError(exchange, 400, messageOf(e));
        } catch (Exception e)
        {
            LOG.warn("files failed", e);
            writeError(exchange, 500, messageOf(e));
        }
    }

    /**
     * 把工作区里的一项交给操作系统的文件管理器（访达/资源管理器）打开：文件与目录
     * 都是「在所在目录里选中它」，与「在访达中显示」同一个动作。
     *
     * <p>沙箱是硬边界：路径先经 {@link FileSystemService#absoluteSync} 解析，越界一律
     * 400——这个端点不会变成「用 HTTP 打开任意本地路径」的后门。命令用
     * {@link ProcessBuilder} 逐参数传，不拼 shell 字符串，路径里的空格、引号都只是
     * 参数的一部分。
     *
     * <p>服务端跑在没有图形界面的机器上（容器、SSH）时命令必然失败：这里如实回 500
     * 并带上子进程的输出，假装成功比报错更糟。
     */
    private void handleReveal(HttpExchange exchange)
    {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod()))
        {
            writeError(exchange, 405, "use POST");
            return;
        }
        try
        {
            JsonNode request = JSON.readTree(readBody(exchange));
            String path = text(request, "path");
            if (path.isEmpty())
            {
                path = ".";
            }
            FileSystemService fs = ctx == null ? null : ctx.get("filesystem");
            if (fs == null)
            {
                writeError(exchange, 400, "filesystem is not enabled");
                return;
            }
            Path target = fs.absoluteSync(path);
            if (!Files.exists(target))
            {
                writeError(exchange, 404, "no such path: " + path);
                return;
            }
            revealInFileManager(target);
            ObjectNode body = JSON.createObjectNode();
            body.put("path", path);
            body.put("target", target.toString());
            body.put("opened", true);
            write(exchange, 200, JSON.writeValueAsBytes(body));
        } catch (IllegalArgumentException e)
        {
            // 越界/空路径是客户端传错，不是服务端故障
            writeError(exchange, 400, messageOf(e));
        } catch (Exception e)
        {
            LOG.warn("reveal failed", e);
            writeError(exchange, 500, messageOf(e));
        }
    }

    /**
     * 把工作区里的一张图片以正确的 Content-Type 直接供出，供网页控制台的内联
     * {@code <img>} 与图片查看器使用。前端只传<b>工作区相对路径</b>，绝对路径、
     * {@code ..} 越界、符号链接逃逸都由 {@link FileSystemService#absoluteSync}
     * 拒掉——这一层是沙箱的一部分，不是「顺便校验」。
     *
     * <p>格式白名单 + 固定 Content-Type + {@code nosniff}：即使有人构造出
     * 「图片扩展名 + 脚本内容」也只会以图片类型供出。SVG 单独加
     * {@code Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; sandbox}
     * 与 {@code Content-Disposition: inline}：SVG 可以内联脚本，sandbox 指令把它
     * 降级成纯静态图，同时不禁止模型看到的缩略图。{@code Cache-Control: no-store}
     * 是因为截图文件会被同名覆盖，不能缓存。
     */
    private void handleMedia(HttpExchange exchange)
    {
        String method = exchange.getRequestMethod();
        if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method))
        {
            writeError(exchange, 405, "use GET");
            return;
        }
        try
        {
            FileSystemService fs = ctx == null ? null : ctx.get("filesystem");
            if (fs == null)
            {
                writeError(exchange, 400, "filesystem is not enabled");
                return;
            }
            String raw = queryParam(exchange, "path");
            if (raw.isEmpty())
            {
                writeError(exchange, 400, "path is required");
                return;
            }
            Path target = fs.absoluteSync(raw);
            String mime = mediaMime(target.getFileName() == null
                    ? "" : target.getFileName().toString());
            if (mime == null)
            {
                writeError(exchange, 415, "unsupported media type");
                return;
            }
            if (!Files.isRegularFile(target))
            {
                writeError(exchange, 404, "no such file: " + raw);
                return;
            }
            long size = Files.size(target);
            if (size > MAX_MEDIA_BYTES)
            {
                writeError(exchange, 413, "media too large: " + size + " bytes");
                return;
            }
            Headers headers = exchange.getResponseHeaders();
            headers.set("Content-Type", mime);
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Cache-Control", "no-store");
            // JDK 的 HttpServer 不允许 HEAD 带 content-length（会告警并丢掉），
            // 文件大小改走自定义头；前端查看器的元信息栏读它
            headers.set("X-Media-Size", String.valueOf(size));
            if ("image/svg+xml".equals(mime))
            {
                headers.set("Content-Security-Policy",
                        "default-src 'none'; style-src 'unsafe-inline'; sandbox");
                headers.set("Content-Disposition", "inline");
            }
            if (!"HEAD".equalsIgnoreCase(method))
            {
                exchange.sendResponseHeaders(200, size);
                try (InputStream in = Files.newInputStream(target);
                     OutputStream out = exchange.getResponseBody())
                {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = in.read(buffer)) > 0)
                    {
                        out.write(buffer, 0, read);
                    }
                }
            } else
            {
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
            }
        } catch (IllegalArgumentException e)
        {
            // 越界/空路径是客户端传错，不是服务端故障
            writeError(exchange, 400, messageOf(e));
        } catch (Exception e)
        {
            LOG.warn("media failed", e);
            writeError(exchange, 500, messageOf(e));
        }
    }

    /**
     * 各平台「在文件管理器里显示这一项」：macOS 用 {@code open -R}，Windows 用
     * {@code explorer /select,}，其余（Linux）没有统一的「选中」语义，退化成打开
     * 所在目录。
     *
     * <p>等命令退出（最多 {@value #REVEAL_TIMEOUT_SECONDS} 秒）而不是只 start：
     * 没有图形界面时失败原因在子进程输出里，丢了就只剩下一个悬空的 200。
     */
    private static void revealInFileManager(Path target) throws Exception
    {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        Path dir = Files.isDirectory(target) ? target : target.getParent();
        List<String> command;
        if (os.contains("mac"))
        {
            command = Arrays.asList("open", "-R", target.toString());
        } else if (os.contains("win"))
        {
            command = Arrays.asList("explorer", "/select," + target);
        } else if (dir != null)
        {
            command = Arrays.asList("xdg-open", dir.toString());
        } else
        {
            throw new IllegalStateException("cannot locate parent of " + target);
        }
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (InputStream in = process.getInputStream())
        {
            byte[] buffer = new byte[1024];
            int read;
            while ((read = in.read(buffer)) > 0 && output.size() < 4096)
            {
                output.write(buffer, 0, read);
            }
        }
        if (!process.waitFor(REVEAL_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        {
            process.destroyForcibly();
            throw new IllegalStateException("超时：" + String.join(" ", command));
        }
        int code = process.exitValue();
        if (code != 0)
        {
            String detail = new String(output.toByteArray(), StandardCharsets.UTF_8).trim();
            throw new IllegalStateException(command.get(0) + " 退出码 " + code
                    + (detail.isEmpty() ? "" : "：" + detail));
        }
    }

    // ---------- 跑一轮 ----------

    /**
     * 跑一轮（读历史、跑 loop、落库都由 {@link SessionService} 负责），返回终态；
     * 被 {@code /stop} 打断时返回 {@link AgentResult.StopReason#CANCELLED}。
     *
     * <p>取消路径比正常路径多做两件事：
     *
     * <ul>
     *   <li>等 {@code call.finished()}：completion 被 dispose 立刻打失败，但
     *       worker 还在收尾当前这次模型调用／工具执行；等它才表示历史落库结束，
     *       下次请求读到的历史已经是完整的；</li>
     *   <li>自己拼一个 CANCELLED 结果：loop 抛的是异常，没人会替调用方说明
     *       “这一轮是怎么结束的”。轮次与工具次数只能从监听器里数出来。</li>
     * </ul>
     */
    private AgentResult runSession(String session, String message, AgentListener listener)
            throws Exception {
        final RunTally tally = new RunTally();
        final AgentListener counted =
                tallying(listener == null ? AgentListener.NONE : listener, tally);
        final AgentCall call = sessions().send(session, message, counted);
        try {
            return call.completion().join();
        } catch (CancellationException e) {
            call.finished().join();
            return new AgentResult("", AgentResult.StopReason.CANCELLED,
                    tally.steps, tally.toolCalls);
        }
    }

    /** 一轮 run 里已发生的轮次与工具次数：取消时没有 AgentResult 可读，只能自己数 */
    private static final class RunTally {

        volatile int steps;

        volatile int toolCalls;

    }

    /** 包一层：除转发给调用方，顺便把轮次与工具次数记进 {@code tally} */
    private static AgentListener tallying(final AgentListener delegate, final RunTally tally) {
        return new AgentListener() {
            @Override
            public void onStep(int step, int visibleTools) {
                tally.steps++;
                delegate.onStep(step, visibleTools);
            }

            @Override
            public void onToolStart(String name, String arguments) {
                delegate.onToolStart(name, arguments);
            }

            @Override
            public void onToolResult(String name, String result) {
                tally.toolCalls++;
                delegate.onToolResult(name, result);
            }

            @Override
            public void onDelta(String text) {
                delegate.onDelta(text);
            }

            @Override
            public void onReply(String content) {
                delegate.onReply(content);
            }

            @Override
            public void onStats(int step, cordis.agent.HistoryStats stats) {
                delegate.onStats(step, stats);
            }

            @Override
            public void onCompacted(CompactionResult result) {
                delegate.onCompacted(result);
            }
        };
    }

    // ---------- 两种响应 ----------

    /** 一次性 JSON：过程事件随响应一起返回，适合脚本与 curl */
    private void chatOnce(HttpExchange exchange, String message, String session)
            throws Exception {
        final List<Map<String, Object>> collected = new ArrayList<Map<String, Object>>();
        final long start = System.currentTimeMillis();
        AgentResult result = runSession(session, message, collector(collected));
        ObjectNode body = JSON.createObjectNode();
        body.put("session", session);
        body.put("answer", result.answer == null ? "" : result.answer);
        body.put("stopReason", String.valueOf(result.stopReason));
        body.put("steps", result.steps);
        body.put("toolCalls", result.toolCalls);
        body.put("elapsedMs", System.currentTimeMillis() - start);
        ArrayNode events = body.putArray("events");
        for (Map<String, Object> event : collected) {
            events.add(JSON.valueToTree(event));
        }
        if (config.debug()) {
            body.setAll((ObjectNode) JSON.valueToTree(statsSummary(statsEventsOf(collected))));
        }
        write(exchange, 200, JSON.writeValueAsBytes(body));
    }

    /**
     * SSE：把后台执行交给 {@link RunStreamHub}，当前 HTTP 连接作为订阅方挂载上去。
     * 即使客户端断开（如刷新页面），后台轮次照常跑完并落库，刷新后可通过
     * {@code GET /stream} 无感续接。
     */
    private void chatStream(HttpExchange exchange, String message, String session)
            throws Exception {
        RunStreamHub.Run run = runHub.open(session, message, sessions().historySync(session));
        // 先订阅再派发 worker：保证首条连接逐片收到所有实时 delta，不被快响应抢跑合并
        RunStreamHub.Subscription initial = run.subscribe();
        try {
            launchStreamingRun(run);
        } catch (RuntimeException e) {
            initial.cancel();
            throw e;
        }
        serveSse(exchange, initial);
    }

    /** 启动已登记的后台流式轮次，不阻塞调用线程 */
    private void launchStreamingRun(final RunStreamHub.Run run) {
        final String session = run.session();
        final String message = run.userMessage();
        final RunTally tally = new RunTally();
        final long start = System.currentTimeMillis();
        final List<Map<String, Object>> statsEvents =
                Collections.synchronizedList(new ArrayList<Map<String, Object>>());
        final AgentListener listener = new AgentListener() {
            @Override
            public void onStep(int step, int visibleTools) {
                if (step == 1) {
                    // 此时会话锁已拿到、压缩已完成、本轮尚未落库：校准一次准确的基线历史
                    try {
                        run.setBaseHistory(sessions().historySync(session));
                    } catch (Exception ignored) {
                        // 校准失败沿用初始快照
                    }
                }
                run.publish(stepEvent(step, visibleTools));
            }

            @Override
            public void onToolStart(String name, String arguments) {
                Map<String, Object> event = event("tool_start");
                event.put("name", name);
                event.put("arguments", brief(arguments, EVENT_RESULT_MAX));
                run.publish(event);
            }

            @Override
            public void onToolResult(String name, String result) {
                Map<String, Object> event = event("tool");
                event.put("name", name);
                event.put("result", brief(result, EVENT_RESULT_MAX));
                run.publish(event);
            }

            @Override
            public void onDelta(String text) {
                run.publishDelta(text);
            }

            @Override
            public void onStats(int step, cordis.agent.HistoryStats stats) {
                Map<String, Object> event = statsEvent(step, stats);
                statsEvents.add(event);
                run.publish(event);
            }

            @Override
            public void onCompacted(CompactionResult result) {
                try {
                    run.setBaseHistory(sessions().historySync(session));
                } catch (Exception ignored) {
                    // 校准失败不影响对话
                }
                run.publish(compactedEvent(result));
            }
        };
        final AgentListener counted = tallying(listener, tally);
        final AgentCall call;
        try {
            call = sessions().send(session, message, counted);
        } catch (RuntimeException e) {
            Map<String, Object> error = event("error");
            error.put("message", messageOf(e));
            runHub.finish(run, error);
            throw e;
        }
        call.completion().handle((result, error) -> {
            if (error == null) {
                runHub.finish(run, buildFinalEvent(session, result, start, statsEvents));
            } else if (error instanceof CancellationException) {
                call.finished().handle((ignored, finishErr) -> {
                    AgentResult cancelled = new AgentResult("", AgentResult.StopReason.CANCELLED,
                            tally.steps, tally.toolCalls);
                    runHub.finish(run, buildFinalEvent(session, cancelled, start, statsEvents));
                });
            } else {
                LOG.warn("chat stream failed, session={}", session, error);
                final Map<String, Object> err = event("error");
                err.put("message", messageOf(error));
                call.finished().handle((ignored, finishErr) -> runHub.finish(run, err));
            }
        });
    }

    private Map<String, Object> buildFinalEvent(String session, AgentResult result,
                                                long start, List<Map<String, Object>> statsEvents) {
        Map<String, Object> finalEvent = event("final");
        finalEvent.put("session", session);
        finalEvent.put("answer", result.answer == null ? "" : result.answer);
        finalEvent.put("stopReason", String.valueOf(result.stopReason));
        finalEvent.put("steps", result.steps);
        finalEvent.put("toolCalls", result.toolCalls);
        finalEvent.put("elapsedMs", System.currentTimeMillis() - start);
        if (config.debug()) {
            List<Map<String, Object>> copy;
            synchronized (statsEvents) {
                copy = new ArrayList<Map<String, Object>>(statsEvents);
            }
            finalEvent.putAll(statsSummary(copy));
        }
        return finalEvent;
    }

    /** 将一个 SSE 订阅句柄输出给当前 HTTP 连接 */
    private static void serveSse(HttpExchange exchange, RunStreamHub.Subscription subscription)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.sendResponseHeaders(200, 0);              // 0 = chunked，长度未知
        try (OutputStream out = exchange.getResponseBody()) {
            subscription.writeTo(out);
        } catch (IOException ignored) {
            // 客户端主动断开（如刷新页面），后台 run 继续执行不受影响
        } finally {
            subscription.cancel();
            exchange.close();
        }
    }

    /**
     * 一次性响应的事件收集器。
     *
     * <p>不需要加锁：{@link AgentListener} 的回调都在本次 run 的同一个 worker
     * 线程上按顺序发生（见其线程契约）。
     */
    private static AgentListener collector(final List<Map<String, Object>> sink) {
        return new AgentListener() {
            @Override
            public void onStep(int step, int visibleTools) {
                sink.add(stepEvent(step, visibleTools));
            }

            @Override
            public void onToolResult(String name, String result) {
                Map<String, Object> event = event("tool");
                event.put("name", name);
                event.put("result", brief(result, EVENT_RESULT_MAX));
                sink.add(event);
            }

            @Override
            public void onStats(int step, cordis.agent.HistoryStats stats) {
                sink.add(statsEvent(step, stats));
            }

            @Override
            public void onCompacted(CompactionResult result) {
                sink.add(compactedEvent(result));
            }
        };
    }

    /** compacted 事件帧：SSE 推帧与一次性 events 数组共用同一形状 */
    private static Map<String, Object> compactedEvent(CompactionResult result) {
        Map<String, Object> event = event("compacted");
        event.put("summarizedTurns", result.summarizedTurns);
        event.put("keptHead", result.keptHeadTurns);
        event.put("keptTail", result.keptTailTurns);
        event.put("beforeChars", result.beforeChars);
        event.put("afterChars", result.afterChars);
        event.put("summaryChars", result.summaryChars);
        return event;
    }

    /** stats 事件帧：SSE 推帧与一次性 events 数组共用同一形状 */
    private static Map<String, Object> statsEvent(int step, cordis.agent.HistoryStats stats) {
        Map<String, Object> event = event("stats");
        event.put("step", step);
        event.put("systemChars", stats.systemChars);
        event.put("historyChars", stats.totalChars);
        event.put("userChars", stats.userChars);
        event.put("assistantChars", stats.assistantChars);
        event.put("toolChars", stats.toolChars);
        event.put("messages", stats.messages);
        return event;
    }

    /** 从收集的事件里挑出 stats 帧（一次性 JSON 路径的汇总用） */
    private static List<Map<String, Object>> statsEventsOf(List<Map<String, Object>> events) {
        List<Map<String, Object>> statsEvents = new ArrayList<Map<String, Object>>();
        for (Map<String, Object> event : events) {
            if ("stats".equals(event.get("type"))) {
                statsEvents.add(event);
            }
        }
        return statsEvents;
    }

    /**
     * debug 模式的 final 汇总：逐次调用的历史文本量（增长曲线）与最后一次
     * 请求的实际文本量（历史 + system）。stats 帧缺失时返回空 Map，不写入。
     */
    private static Map<String, Object> statsSummary(List<Map<String, Object>> statsEvents) {
        Map<String, Object> summary = new LinkedHashMap<String, Object>();
        if (statsEvents.isEmpty()) {
            return summary;
        }
        List<Integer> byStep = new ArrayList<Integer>();
        int lastRequest = 0;
        for (Map<String, Object> stats : statsEvents) {
            int historyChars = (Integer) stats.get("historyChars");
            int systemChars = (Integer) stats.get("systemChars");
            byStep.add(historyChars);
            lastRequest = historyChars + systemChars;
        }
        summary.put("requestCharsByStep", byStep);
        summary.put("finalRequestChars", lastRequest);
        return summary;
    }

    private static Map<String, Object> stepEvent(int step, int visibleTools) {
        Map<String, Object> event = event("step");
        event.put("index", step);
        event.put("tools", visibleTools);
        return event;
    }

    private static Map<String, Object> event(String type) {
        Map<String, Object> event = new LinkedHashMap<String, Object>();
        event.put("type", type);
        return event;
    }

    /** 与 MemoryService 保持一致的侧边栏单行标题截断（用于尚未落库的首轮活跃会话） */
    private static String sessionTitle(String content) {
        if (content == null) {
            return "";
        }
        String flat = content.replaceAll("\\s+", " ").trim();
        return flat.length() > 40 ? flat.substring(0, 40) + "…" : flat;
    }

    // ---------- 内部装配 ----------

    /**
     * 会话服务：一轮对话的读历史、跑 loop、落库、删除、打断全在它里面，
     * 本类只负责协议。
     *
     * <p>每次从上下文取而不是存字段：依赖关系留在图上（谁提供、何时可卸载
     * 由 fiber 状态机决定），宿主不额外持有半个引用，也就不会出现"字段还在、
     * 服务已经卸载"的悬空句柄。
     */
    private SessionService sessions() {
        SessionService service = ctx == null ? null : ctx.get("sessions");
        if (service == null) {
            throw new IllegalStateException("sessions service is not ready");
        }
        return service;
    }

    private List<Tool> visibleTools() {
        ToolService tools = ctx == null ? null : ctx.get("agent.tools");
        return tools == null ? new ArrayList<Tool>() : tools.snapshot();
    }

    private int skillCount() {
        SkillService skills = ctx == null ? null : ctx.get("skills");
        return skills == null ? 0 : skills.list().size();
    }

    /**
     * 解析 SQLite 记忆库路径：
     * <ol>
     *   <li>显式传了 {@code --memory} / {@code Config.memory} / {@code CORDIS_JAVA_MEMORY} → 直接使用；</li>
     *   <li>未显式指定但工作区内已存在老库 {@code <root>/memory.db} → 自动沿用，避免升级后丢历史；</li>
     *   <li>否则按工作区真实路径计算 {@code ~/.cordis/workspaces/<目录名>-<8位hash>/memory.db}，
     *       物理脱离工作区沙箱，防止模型或脚本误删。</li>
     * </ol>
     */
    private Path resolveMemoryPath(Path realRoot, Path configured) throws IOException {
        Path resolved;
        if (configured != null) {
            resolved = configured.toAbsolutePath().normalize();
            legacyMemoryInWorkspace = false;
        } else {
            Path legacy = realRoot.resolve("memory.db");
            if (Files.exists(legacy)) {
                resolved = legacy;
                legacyMemoryInWorkspace = true;
                LOG.info("reusing legacy workspace memory.db at {} (move to {} or pass --memory"
                        + " to keep memory outside workspace)",
                        legacy, defaultExternalMemoryPath(realRoot));
            } else {
                resolved = defaultExternalMemoryPath(realRoot);
                legacyMemoryInWorkspace = false;
            }
        }
        Path parent = resolved.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        return canonicalPath(resolved);
    }

    /** 计算默认外部记忆库路径：{@code ~/.cordis/workspaces/<sanitizedName>-<sha256前8位>/memory.db} */
    public static Path defaultExternalMemoryPath(Path realRoot) {
        Path home = Paths.get(System.getProperty("user.home", ".")).toAbsolutePath().normalize();
        return home.resolve(".cordis")
                .resolve("workspaces")
                .resolve(workspaceKey(realRoot))
                .resolve("memory.db");
    }

    private static String workspaceKey(Path realRoot) {
        Path fileName = realRoot.getFileName();
        String rawName = fileName == null ? "" : fileName.toString();
        String safe = rawName.replaceAll("[^a-zA-Z0-9._-]", "_");
        while (safe.startsWith("_")) {
            safe = safe.substring(1);
        }
        while (safe.endsWith("_")) {
            safe = safe.substring(0, safe.length() - 1);
        }
        if (safe.isEmpty()) {
            safe = "workspace";
        }
        if (safe.length() > 32) {
            safe = safe.substring(0, 32);
        }
        return safe + "-" + shortSha256(realRoot.toString());
    }

    private static String shortSha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                int b = digest[i] & 0xff;
                if (b < 0x10) {
                    hex.append('0');
                }
                hex.append(Integer.toHexString(b));
            }
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }

    /** 规范化目标文件路径：若父目录存在则按其真实路径解析，与 FileSystemService 沙箱口径一致 */
    private static Path canonicalPath(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        if (parent != null && Files.exists(parent)) {
            try {
                return parent.toRealPath().resolve(normalized.getFileName());
            } catch (IOException ignored) {
                // 退回词法路径
            }
        }
        return normalized;
    }

    private ApprovalGate approval(Path resolvedMemoryPath) {
        ApprovalGate base = config.approval() != null
                ? config.approval()
                : (config.allowWrite() ? request -> true : ApprovalGate.denyAll());
        return protectMemory(base, resolvedMemoryPath);
    }

    /**
     * 兜底防线：无论是否开启 {@code --allow-write} 或注入自定义关口，一律禁止文件工具
     * 写入、编辑或删除当前记忆库及其 SQLite 附属文件（{@code -wal/-shm/-journal}）。
     */
    private static ApprovalGate protectMemory(final ApprovalGate delegate, Path resolvedMemoryPath) {
        if (resolvedMemoryPath == null) {
            return delegate;
        }
        final Set<Path> guarded = new HashSet<Path>();
        Path base = canonicalPath(resolvedMemoryPath);
        guarded.add(base);
        String name = base.getFileName().toString();
        guarded.add(base.resolveSibling(name + "-wal"));
        guarded.add(base.resolveSibling(name + "-shm"));
        guarded.add(base.resolveSibling(name + "-journal"));
        return request -> {
            if (request != null && request.path != null) {
                Path target = canonicalPath(Paths.get(request.path));
                if (guarded.contains(target)) {
                    LOG.warn("blocked {} on protected memory database: {}",
                            request.action, request.path);
                    return false;
                }
            }
            return delegate.approve(request);
        };
    }

    private static LlmClient createLlm(Config config) {
        if (config.appId() == null || config.appId().trim().isEmpty()) {
            throw new IllegalStateException("missing model credential: set environment"
                    + " variable " + ENV_APP_ID + ", or pass a LlmClient via"
                    + " Config.llm(...)");
        }
        if (config.baseUrl() == null || config.baseUrl().trim().isEmpty()) {
            throw new IllegalStateException("missing LLM gateway: set environment"
                    + " variable " + ENV_BASE_URL + " or --base-url, or pass a"
                    + " LlmClient via Config.llm(...)");
        }
        return new OpenAiLlmClient(config.baseUrl(), config.appId(), config.model(), true,
                config.maxTokens());
    }

    // ---------- HTTP 工具 ----------

    private byte[] readBody(HttpExchange exchange) throws Exception {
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

    private static boolean acceptsEventStream(HttpExchange exchange) {
        String accept = exchange.getRequestHeaders().getFirst("Accept");
        return accept != null && accept.contains("text/event-stream");
    }

    private static void write(HttpExchange exchange, int status, byte[] body) throws Exception {
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static void writeError(HttpExchange exchange, int status, String message) {
        try {
            ObjectNode body = JSON.createObjectNode();
            body.put("error", message == null ? "" : message);
            write(exchange, status, JSON.writeValueAsBytes(body));
        } catch (Exception ignored) {
            exchange.close();
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? "" : value.asText("").trim();
    }

    /** 取 query 参数（已 URL 解码）；缺失或非法编码都当空串，调用方自己定默认值 */
    private static String queryParam(HttpExchange exchange, String name) {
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

    private static String brief(String text, int max) {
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
    private static String messageOf(Throwable error) {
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

    // ---------- 命令行 ----------

    public static void main(String[] args) throws Exception {
        Config config;
        try {
            config = Config.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println("[agent-server] " + e.getMessage());
            System.err.println("[agent-server] 用 --help 看用法");
            System.exit(2);
            return;
        }
        if (config.help()) {
            printUsage();
            return;
        }
        final AgentServer server = new AgentServer(config);
        try {
            server.start();
        } catch (Exception e) {
            System.err.println("[agent-server] 启动失败：" + messageOf(e));
            System.exit(1);
            return;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(server::close,
                "agent-server-shutdown"));
        printBanner(server);
        server.await();
    }

    private static void printBanner(AgentServer server) {
        System.out.println("[agent-server] listening on http://"
                + server.config.host() + ":" + server.port());
        if (server.config.configFile() != null) {
            System.out.println("[agent-server] config: "
                    + server.config.configFile().toAbsolutePath().normalize()
                    + "（命令行参数优先）");
        }
        System.out.println("[agent-server] workspace: "
                + server.config.root().toAbsolutePath());
        System.out.println("[agent-server] memory: "
                + server.memoryPath()
                + (server.legacyMemoryInWorkspace
                        ? "（沿用工作区内旧库，已禁止文件工具改删；可改用 --memory 移出工作区）"
                        : "（SQLite；问答主干跨重启可续接，工具过程只存档不重发）"));
        System.out.println("[agent-server] model: " + server.config.modelName());
        System.out.println("[agent-server] write: "
                + (server.config.approval() != null ? "custom gate"
                        : (server.config.allowWrite() ? "allowed (--allow-write)"
                                : "denied (只读；需要写入时加 --allow-write)")));
        System.out.println("[agent-server] skills: " + server.skillCount()
                + "  tools: " + server.visibleTools().size());
        System.out.println("[agent-server] debug: " + (server.config.debug()
                ? "on（SSE stats 帧 + final 汇总）" : "off（--debug 开启观测）"));
        CompactionPolicy compaction = server.config.compaction();
        if (compaction.enabled()) {
            System.out.println("[agent-server] compact: on（保前 " + compaction.keepHeadTurns
                    + " 轮 + 最近 " + compaction.keepTailTurns + " 轮；阈值 "
                    + (compaction.triggerTurns > 0 ? compaction.triggerTurns + " 轮" : "不限轮数")
                    + " / "
                    + (compaction.triggerChars > 0 ? compaction.triggerChars + " 字符" : "不限字符")
                    + "）");
        } else {
            System.out.println("[agent-server] compact: off（--no-compact 已关闭上下文压缩）");
        }
        HttpAccessPolicy httpPolicy = server.config.httpPolicy();
        String httpLine;
        if (httpPolicy == null) {
            httpLine = server.config.httpAccess() != null
                    ? "off (已有白名单，但需 --enable-http 才装配 http 工具；白名单对浏览器仍生效)"
                    : "off (用 --enable-http 启用；--allow-host 只提供白名单)";
        } else if (server.config.httpDenyAll()) {
            httpLine = "on (无白名单：所有请求都会被拒，用 --allow-host 放行)";
        } else if (httpPolicy.open()) {
            httpLine = "on (全部主机放行 —— 模型可访问任意 http/https 地址，仅建议本地调试)";
        } else {
            httpLine = "on (白名单逐跳校验)";
        }
        System.out.println("[agent-server] http tools: " + httpLine);
        if (server.config.cdpBrowser()) {
            HttpAccessPolicy cdpPolicy = server.config.browserPolicy();
            String remote = server.config.cdpRemote();
            String prefix = remote.isEmpty() ? "" : "远程浏览器 " + remote + "；";
            String cdpLine;
            if (server.config.browserDenyAll()) {
                cdpLine = "on (" + prefix + "无白名单：所有导航都会被拒，用 --allow-host 放行)";
            } else if (cdpPolicy.open()) {
                cdpLine = "on (" + prefix + "全部主机放行 —— 仅建议本地调试)";
            } else {
                cdpLine = "on (" + prefix + "白名单逐跳校验，纯 CDP 引擎，截图落在 <root>/screenshots)";
            }
            System.out.println("[agent-server] cdp tools: " + cdpLine);
        } else {
            System.out.println("[agent-server] cdp tools: off (用 --enable-cdp 启用)");
        }
        CommandPolicy execPolicy = server.config.execPolicy();
        if (execPolicy == null) {
            System.out.println("[agent-server] exec: off (用 --allow-exec <program> 放行后启用"
                    + " run_script——它能在工作区内跑脚本，是本服务唯一能写到工作区外的能力)");
        } else {
            ShellService shell = server.context() == null ? null : server.context().get("shell");
            String tree = shell == null || !shell.canKillProcessTree()
                    ? "；⚠ 无法清理整棵进程树（超时只杀直接子进程）" : "";
            System.out.println("[agent-server] exec: on (allowlist="
                    + server.config.execAllowlist() + ", 默认解释器="
                    + server.config.execInterpreter() + ", timeout="
                    + server.config.execTimeoutMs() + "ms" + tree + ")");
            if (server.approvals != null) {
                System.out.println("[agent-server] exec approval: on (网页控制台确认；"
                        + "超时 " + server.approvals.timeoutMs() + "ms 后自动拒绝)");
                if (!isLoopback(server.config.host())) {
                    System.out.println("[agent-server] ⚠ 绑定了非回环地址 " + server.config.host()
                            + "：审批端点对同网段可见，相当于把执行许可交给网络");
                }
                if (server.visibleTools().stream().noneMatch(t -> "run_script".equals(t.name()))) {
                    System.out.println("[agent-server] ⚠ 审批已开但 run_script 未装配："
                            + "检查 --allow-exec 是否给了程序");
                }
            }
        }
        if (server.skillCount() == 0) {
            System.out.println("[agent-server] 提示：把技能放到 "
                    + server.config.root().toAbsolutePath().resolve("skills")
                    + "/<名字>/SKILL.md，重启后出现在 system 清单里");
        }
        System.out.println();
        System.out.println("网页控制台： http://" + browseHost(server.config.host()) + ":"
                + server.port() + "/");
        System.out.println();
        System.out.println("试试：");
        System.out.println("  java -cp target/classes:$(cat /tmp/cp.txt) cordis.app.AgentCli");
        System.out.println("  或 curl -s -X POST http://" + server.config.host() + ":"
                + server.port() + "/chat \\");
        System.out.println("       -H 'Content-Type: application/json' \\");
        System.out.println("       -d '{\"message\":\"看一下工作区有哪些文件\"}'");
        System.out.println("Ctrl-C 退出");
    }

    /** 监听 0.0.0.0 / :: 时打印回环地址——通配地址点不进浏览器 */
    private static String browseHost(String host) {
        if ("0.0.0.0".equals(host) || "::".equals(host) || "[::]".equals(host))
        {
            return "127.0.0.1";
        }
        return host;
    }

    /**
     * 是否只对本机开放。审批端点认的是"谁先点了允许"，绑到通配地址就意味着
     * 同网段的任何人都能替用户点头——banner 要为此说一句话。
     */
    private static boolean isLoopback(String host) {
        return "127.0.0.1".equals(host) || "::1".equals(host) || "[::1]".equals(host)
                || "localhost".equalsIgnoreCase(host);
    }

    private static void printUsage() {
        System.out.println("用法: cordis.app.AgentServer [选项]");
        System.out.println();
        System.out.println("  --port <n>        监听端口，默认 " + DEFAULT_PORT + "（0 = 系统分配）");
        System.out.println("  --bind <host>     绑定地址，默认 " + DEFAULT_HOST);
        System.out.println("  --root <dir>      工作区目录，默认 ./agent-workspace");
        System.out.println("  --memory <file>   SQLite 记忆库路径，默认 ~/.cordis/workspaces/<工作区>-<hash>/memory.db"
                + "（老工作区已存在 <root>/memory.db 时自动沿用；也可用 " + ENV_MEMORY + " 指定）");
        System.out.println("  --skills <dir>    技能目录，默认 <root>/skills");
        System.out.println("  --max-steps <n>   单次对话的模型轮数上限，默认 "
                + AgentPlugin.DEFAULT_MAX_STEPS
                + "（打满后强制收尾：不带工具再问一次出总结）");
        System.out.println("  --max-tokens <n>  单次响应的输出上限（max_tokens），默认 0 = 不下发、"
                + "由网关决定；模型写大文件被截断时调大（如 8192）");
        System.out.println("  --model <name>    模型名，默认 " + DEFAULT_MODEL);
        System.out.println("  --base-url <url>  OpenAI 兼容网关地址，默认 " + DEFAULT_BASE_URL
                + "（也可用环境变量 " + ENV_BASE_URL + " 覆盖）");
        System.out.println("  --allow-write     放行文件写入（默认为只读：写操作被拒绝）");
        System.out.println("  --debug            观测模式：SSE 推 stats 帧、final 带逐次历史文本统计");
        System.out.println("  --compact-keep-head <n>     上下文压缩：保留前 n 轮原文，默认 "
                + CompactionPolicy.DEFAULT_KEEP_HEAD);
        System.out.println("  --compact-keep-tail <n>     上下文压缩：保留最近 n 轮原文，默认 "
                + CompactionPolicy.DEFAULT_KEEP_TAIL);
        System.out.println("  --compact-trigger-turns <n> 上下文压缩触发轮数阈值，默认 "
                + CompactionPolicy.DEFAULT_TRIGGER_TURNS + "（0 = 关闭按轮触发）");
        System.out.println("  --compact-trigger-chars <n> 上下文压缩触发字符阈值，默认 "
                + CompactionPolicy.DEFAULT_TRIGGER_CHARS + "（0 = 关闭按字符触发）");
        System.out.println("  --no-compact                关闭上下文压缩");
        System.out.println("  --allow-host <h>  允许模型访问的主机，可重复（如 api.example.com、"
                + "*.corp.com；'*' = 放行全部主机，仅建议本地调试）；是 http 与浏览器共用的"
                + "白名单，本身不装配 http 工具");
        System.out.println("  --enable-http     装配 http_get/http_post；不写则不装配 http 工具。"
                + "单独写时策略为 deny-all（所有请求都会被拒），再配 --allow-host 才放行；默认关闭");
        System.out.println("  --enable-cdp      装配 cdp_* 工具（纯 CDP 浏览器引擎，直连 Chrome DevTools"
                + " Protocol，无需 node），导航闸门复用 --allow-host；默认关闭");
        System.out.println("  --cdp-chrome <path>  CDP 引擎用的 Chrome/Chromium 可执行文件；不写则自动探测"
                + "（也可用环境变量 " + ENV_CDP_CHROME + "）");
        System.out.println("  --cdp-remote <url>  CDP 引擎不启动本地 Chrome，连到外部已运行的浏览器"
                + "（如 http://browser:9222，或直接给 ws://...，也支持 host:9222）；"
                + "给出后忽略 --cdp-chrome / --cdp-headful，服务关闭时只断连接、不杀对端浏览器");
        System.out.println("  --cdp-headful      CDP 引擎有界面启动 Chrome（默认无头）");
        System.out.println("  --allow-exec <prog>  允许模型执行的本机程序，可重复（如 python3、sh、node）；"
                + "不写则不装配 run_script。脚本必须先写进工作区再执行，argv 不经过 shell");
        System.out.println("  --exec-timeout <ms>  单次执行超时，默认 "
                + ShellService.DEFAULT_TIMEOUT_MS + "（超时会清理整棵进程树）");
        System.out.println("  --exec-approve    每次执行前先在网页控制台确认（需至少一个 --allow-exec）；"
                + "默认不审，只靠白名单。没人点满 " + ApprovalBoard.DEFAULT_TIMEOUT_MS
                + "ms 就自动拒绝");
        System.out.println("  --config <file>   指定配置文件（-c / --config= 等价；默认自动查找");
        System.out.println("                    <cordis.home>/" + DEFAULT_CONFIG_FILE
                + " 或 ./" + DEFAULT_CONFIG_FILE + "；也可用 " + ENV_CONFIG + " 指定）");
        System.out.println("  --no-config       忽略配置文件（不自动加载 " + DEFAULT_CONFIG_FILE + "）");
        System.out.println("  --help            显示本帮助");
        System.out.println();
        System.out.println("凭证只从环境变量读：" + ENV_APP_ID + " / " + ENV_BASE_URL
                + " / " + ENV_MODEL + " / " + ENV_MAX_TOKENS);
    }

    // ---------- 配置 ----------

    /**
     * 服务配置。除 appId 需显式提供外，其余字段均有可用默认值，链式设置。
     *
     * <p>命令行入口用 {@link #parse(String[])} 组装；宿主直接 new 后按需设置。
     */
    public static final class Config {

        private int port = DEFAULT_PORT;

        private String host = DEFAULT_HOST;

        private Path root = Paths.get("agent-workspace");

        private Path memory;

        private Path skillsDir;

        private String appId;

        private String baseUrl = DEFAULT_BASE_URL;

        private String model = DEFAULT_MODEL;

        private int maxSteps = AgentPlugin.DEFAULT_MAX_STEPS;

        /** 单次响应输出上限；0 = 不下发，由网关默认值决定（见 {@link #ENV_MAX_TOKENS}） */
        private int maxTokens;

        private boolean allowWrite;

        private HttpAccessPolicy httpAccess;

        /** 是否装配 http 工具（--enable-http）；不写就不装，白名单（httpAccess）单独存在时只供浏览器复用 */
        private boolean httpEnabled;

        private int httpTimeoutMs = 15000;

        private int httpMaxResponseBytes = 65536;

        /** 浏览器单独的导航策略；null 表示复用 {@link #httpAccess}，两者都空则 deny-all */
        private HttpAccessPolicy browserAccess;

        private int browserTimeoutMs = 20000;

        /** 是否装配纯 CDP 浏览器引擎（工具名 cdp_*） */
        private boolean cdpBrowser;

        /** CDP 引擎用的 Chrome 路径；空串 = 自动探测本机 Chrome/Chromium/Edge */
        private String cdpChrome = "";

        /** CDP 引擎连的外部浏览器地址（http://host:9222 或 ws://...）；空串 = 本地拉起 Chrome */
        private String cdpRemote = "";

        private boolean cdpHeadless = true;

        /** 命令执行策略；null 表示不装配 run_script（默认） */
        private CommandPolicy execPolicy;

        /** 白名单里的程序名：只用于 /health、banner 与默认解释器 */
        private final List<String> execAllow = new ArrayList<String>();

        /** 模型没写 interpreter 时用的默认解释器；null 表示取 {@link #execAllow} 第一个 */
        private String execInterpreter;

        private long execTimeoutMs = ShellService.DEFAULT_TIMEOUT_MS;

        /** 是否把每次执行挂起、等网页控制台点头（{@code --exec-approve}） */
        private boolean execApprove;

        private long execApproveTimeoutMs = ApprovalBoard.DEFAULT_TIMEOUT_MS;

        private String system;

        private LlmClient llm;

        private ApprovalGate approval;

        private WorkspaceInitializer initializer;

        private final List<Tool> tools = new ArrayList<Tool>();

        private boolean help;

        private boolean debug;

        private CompactionPolicy compaction = CompactionPolicy.defaults();

        private Path configFile;

        public static Config parse(String[] args) {
            String homeProp = System.getProperty(PROP_HOME);
            Path home = (homeProp == null || homeProp.trim().isEmpty())
                    ? null : Paths.get(homeProp.trim());
            return parse(args, home, Paths.get(""));
        }

        /**
         * 解析命令行参数并按需合并 {@code cordis.config}（优先级：命令行 > 配置文件 > 环境变量 > 默认值）。
         * 包内可见重载供单测传入隔离的 {@code cordisHome} 与 {@code workDir}。
         */
        static Config parse(String[] args, Path cordisHome, Path workDir) {
            final List<String> cliArgs = new ArrayList<String>(args.length);
            String explicitConfig = null;
            boolean useConfig = true;
            boolean hasHelp = false;
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if ("--config".equals(arg) || "-c".equals(arg)) {
                    explicitConfig = value(args, ++i, arg);
                } else if (arg.startsWith("--config=")) {
                    explicitConfig = arg.substring("--config=".length());
                } else if ("--no-config".equals(arg)) {
                    useConfig = false;
                } else {
                    if ("--help".equals(arg) || "-h".equals(arg)) {
                        hasHelp = true;
                    }
                    cliArgs.add(arg);
                }
            }

            Path resolvedConfig = null;
            List<String> effective = new ArrayList<String>();
            if (useConfig && !hasHelp) {
                resolvedConfig = resolveConfigFile(explicitConfig, cordisHome, workDir);
                if (resolvedConfig != null) {
                    effective.addAll(readConfigFile(resolvedConfig));
                }
            }
            effective.addAll(cliArgs);
            String[] merged = effective.toArray(new String[effective.size()]);

            Config config = new Config();
            config.configFile = resolvedConfig;
            config.appId = env(ENV_APP_ID, null);
            config.baseUrl = env(ENV_BASE_URL, DEFAULT_BASE_URL);
            config.model = env(ENV_MODEL, DEFAULT_MODEL);
            String envMemory = env(ENV_MEMORY, null);
            if (envMemory != null) {
                config.memory = Paths.get(expandHome(envMemory));
            }
            String maxTokens = env(ENV_MAX_TOKENS, null);
            config.maxTokens = maxTokens == null ? 0 : number(ENV_MAX_TOKENS, maxTokens);
            final List<String> allowedHosts = new ArrayList<String>();
            final List<String> allowedPrograms = new ArrayList<String>();
            boolean cdpHeadfulRequested = false;
            int compactKeepHead = CompactionPolicy.DEFAULT_KEEP_HEAD;
            int compactKeepTail = CompactionPolicy.DEFAULT_KEEP_TAIL;
            int compactTriggerTurns = CompactionPolicy.DEFAULT_TRIGGER_TURNS;
            int compactTriggerChars = CompactionPolicy.DEFAULT_TRIGGER_CHARS;
            boolean noCompact = false;
            for (int i = 0; i < merged.length; i++) {
                String arg = merged[i];
                if ("--help".equals(arg) || "-h".equals(arg)) {
                    config.help = true;
                } else if ("--allow-write".equals(arg)) {
                    config.allowWrite = true;
                } else if ("--debug".equals(arg)) {
                    config.debug = true;
                } else if ("--compact-keep-head".equals(arg)) {
                    compactKeepHead = number(arg, value(merged, ++i, arg));
                } else if ("--compact-keep-tail".equals(arg)) {
                    compactKeepTail = number(arg, value(merged, ++i, arg));
                } else if ("--compact-trigger-turns".equals(arg)) {
                    compactTriggerTurns = number(arg, value(merged, ++i, arg));
                } else if ("--compact-trigger-chars".equals(arg)) {
                    compactTriggerChars = number(arg, value(merged, ++i, arg));
                } else if ("--no-compact".equals(arg)) {
                    noCompact = true;
                } else if ("--allow-host".equals(arg)) {
                    allowedHosts.add(value(merged, ++i, arg));
                } else if ("--enable-http".equals(arg)) {
                    config.httpEnabled = true;
                } else if ("--enable-cdp".equals(arg)) {
                    config.cdpBrowser = true;
                } else if ("--cdp-chrome".equals(arg)) {
                    config.cdpChrome = value(merged, ++i, arg);
                } else if ("--cdp-remote".equals(arg)) {
                    config.cdpRemote = value(merged, ++i, arg).trim();
                } else if ("--cdp-headful".equals(arg)) {
                    config.cdpHeadless = false;
                    cdpHeadfulRequested = true;
                } else if ("--allow-exec".equals(arg)) {
                    allowedPrograms.add(program(value(merged, ++i, arg)));
                } else if ("--exec-timeout".equals(arg)) {
                    config.execTimeoutMs = number(arg, value(merged, ++i, arg));
                } else if ("--exec-approve".equals(arg)) {
                    config.execApprove = true;
                } else if ("--port".equals(arg)) {
                    config.port = number(arg, value(merged, ++i, arg));
                } else if ("--bind".equals(arg)) {
                    config.host = value(merged, ++i, arg);
                } else if ("--root".equals(arg)) {
                    config.root = Paths.get(expandHome(value(merged, ++i, arg)));
                } else if ("--memory".equals(arg)) {
                    config.memory = Paths.get(expandHome(value(merged, ++i, arg)));
                } else if ("--skills".equals(arg)) {
                    config.skillsDir = Paths.get(expandHome(value(merged, ++i, arg)));
                } else if ("--max-steps".equals(arg)) {
                    config.maxSteps = number(arg, value(merged, ++i, arg));
                } else if ("--max-tokens".equals(arg)) {
                    config.maxTokens = number(arg, value(merged, ++i, arg));
                } else if ("--model".equals(arg)) {
                    config.model = value(merged, ++i, arg);
                } else if ("--base-url".equals(arg)) {
                    config.baseUrl = value(merged, ++i, arg);
                } else {
                    throw new IllegalArgumentException("unknown option: " + arg);
                }
            }
            if (!allowedHosts.isEmpty()) {
                config.httpAccess = HttpAccessPolicy.hosts(
                        allowedHosts.toArray(new String[allowedHosts.size()]));
            }
            if (!allowedPrograms.isEmpty()) {
                // 空名单会给 denyAll：那样就没意义了，所以直接报错，而不是安静地不装
                config.execPolicy = CommandPolicy.allowlist(
                        allowedPrograms.toArray(new String[allowedPrograms.size()]));
                config.execAllow.addAll(allowedPrograms);
            }
            if (config.execApprove && config.execPolicy == null) {
                // 人审是白名单之上的一道，不能反过来替代白名单
                throw new IllegalArgumentException("--exec-approve 需要至少一个 --allow-exec："
                        + "审批只在白名单内部生效，不会自己放开程序");
            }
            if (!config.cdpRemote.isEmpty() && !config.cdpChrome.isEmpty()) {
                throw new IllegalArgumentException("--cdp-remote 与 --cdp-chrome 不能同时使用："
                        + "前者连外部浏览器，后者启动本地 Chrome");
            }
            if (!config.cdpRemote.isEmpty() && cdpHeadfulRequested) {
                throw new IllegalArgumentException("--cdp-remote 与 --cdp-headful 不能同时使用："
                        + "远程浏览器有没有界面由对端决定");
            }
            config.compaction = noCompact
                    ? CompactionPolicy.disabled()
                    : new CompactionPolicy(compactKeepHead, compactKeepTail,
                            compactTriggerTurns, compactTriggerChars);
            return config;
        }

        private static Path resolveConfigFile(String explicitConfig, Path cordisHome, Path workDir) {
            String chosen = explicitConfig;
            if (chosen == null || chosen.trim().isEmpty()) {
                chosen = env(ENV_CONFIG, null);
            }
            if (chosen != null && !chosen.trim().isEmpty()) {
                Path path = Paths.get(expandHome(chosen.trim()));
                if (!Files.isRegularFile(path)) {
                    throw new IllegalArgumentException("配置文件不存在：" + path);
                }
                return path;
            }
            if (cordisHome != null) {
                Path inHome = cordisHome.resolve(DEFAULT_CONFIG_FILE);
                if (Files.isRegularFile(inHome)) {
                    return inHome;
                }
            }
            if (workDir != null) {
                Path inWork = workDir.resolve(DEFAULT_CONFIG_FILE);
                if (Files.isRegularFile(inWork)) {
                    return inWork;
                }
            }
            return null;
        }

        private static List<String> readConfigFile(Path file) {
            List<String> lines;
            try {
                lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalArgumentException("读取配置文件失败（" + file + "）：" + e.getMessage());
            }
            List<String> out = new ArrayList<String>();
            for (int i = 0; i < lines.size(); i++) {
                String raw = lines.get(i);
                if (i == 0 && raw.startsWith("\uFEFF")) {
                    raw = raw.substring(1);
                }
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    LOG.warn("config {} line {} is not key=value, skipped: {}", file, i + 1, line);
                    continue;
                }
                String key = line.substring(0, eq).trim();
                String val = line.substring(eq + 1).trim();
                if ("port".equals(key) || "bind".equals(key) || "model".equals(key)
                        || "base-url".equals(key) || "max-steps".equals(key)
                        || "max-tokens".equals(key) || "exec-timeout".equals(key)
                        || "compact-keep-head".equals(key) || "compact-keep-tail".equals(key)
                        || "compact-trigger-turns".equals(key) || "compact-trigger-chars".equals(key)
                        || "cdp-chrome".equals(key) || "cdp-remote".equals(key)) {
                    out.add("--" + key);
                    out.add(val);
                } else if ("root".equals(key) || "memory".equals(key) || "skills".equals(key)) {
                    out.add("--" + key);
                    out.add(expandHome(val));
                } else if ("allow-host".equals(key) || "allow-exec".equals(key)) {
                    for (String item : val.split("[,\\s]+")) {
                        if (!item.isEmpty()) {
                            out.add("--" + key);
                            out.add(item);
                        }
                    }
                } else if ("allow-write".equals(key) || "debug".equals(key)
                        || "enable-http".equals(key) || "enable-cdp".equals(key)
                        || "cdp-headful".equals(key) || "exec-approve".equals(key)
                        || "no-compact".equals(key)) {
                    if (isTrue(val)) {
                        out.add("--" + key);
                    } else if (!isFalse(val)) {
                        LOG.warn("config {} line {} invalid boolean for {}: '{}' (treated as false)",
                                file, i + 1, key, val);
                    }
                } else {
                    LOG.warn("config {} line {} unknown key '{}', ignored", file, i + 1, key);
                }
            }
            return out;
        }

        private static boolean isTrue(String value) {
            return "1".equals(value) || "true".equalsIgnoreCase(value)
                    || "yes".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value);
        }

        private static boolean isFalse(String value) {
            return "0".equals(value) || "false".equalsIgnoreCase(value)
                    || "no".equalsIgnoreCase(value) || "off".equalsIgnoreCase(value);
        }

        private static String expandHome(String path) {
            if (path == null) {
                return "";
            }
            String home = System.getProperty("user.home");
            if (home == null || home.isEmpty()) {
                return path;
            }
            if ("~".equals(path)) {
                return home;
            }
            if (path.startsWith("~/") || path.startsWith("~\\")) {
                return home + path.substring(1);
            }
            return path;
        }

        /**
         * 归一化 {@code --allow-exec} 的值：与 {@link CommandPolicy#allowlist}
         * 一致地只看最后一段文件名（{@code /usr/bin/python3} → {@code python3}），
         * 并在这里拒掉 {@code *}——「放行全部程序」不是一条该藏在命令行里的决定。
         */
        private static String program(String text) {
            String program = text == null ? "" : text.trim();
            int slash = program.lastIndexOf('/');
            if (slash >= 0) {
                program = program.substring(slash + 1);
            }
            if (program.isEmpty()) {
                throw new IllegalArgumentException("--allow-exec needs a program name");
            }
            if ("*".equals(program)) {
                throw new IllegalArgumentException("--allow-exec does not accept '*':"
                        + " 列明具体程序（每个名字都意味着把一条执行路径交给模型）");
            }
            return program;
        }

        private static String value(String[] args, int index, String option) {
            if (index >= args.length) {
                throw new IllegalArgumentException(option + " needs a value");
            }
            return args[index];
        }

        private static int number(String option, String text) {
            try {
                return Integer.parseInt(text);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(option + " expects a number, got: " + text);
            }
        }

        private static String env(String name, String fallback) {
            String value = System.getenv(name);
            return value == null || value.trim().isEmpty() ? fallback : value.trim();
        }

        public Config port(int port) {
            this.port = port;
            return this;
        }

        public Config host(String host) {
            this.host = host;
            return this;
        }

        public Config root(Path root) {
            this.root = root;
            return this;
        }

        /** 显式指定 SQLite 记忆库文件路径；传 null 则使用默认按工作区分隔的外部路径 */
        public Config memory(Path memory) {
            this.memory = memory;
            return this;
        }

        public Config skillsDir(Path skillsDir) {
            this.skillsDir = skillsDir;
            return this;
        }

        public Config appId(String appId) {
            this.appId = appId;
            return this;
        }

        public Config baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        public Config model(String model) {
            this.model = model;
            return this;
        }

        public Config maxSteps(int maxSteps) {
            this.maxSteps = maxSteps;
            return this;
        }

        /** 放行一切文件写入；等价于 {@code approval(request -> true)} */
        public Config allowWrite(boolean allowWrite) {
            this.allowWrite = allowWrite;
            return this;
        }

        /**
         * 给 http 工具（以及复用它的浏览器）指定访问策略；策略对每一跳重定向都会
         * 重新求值。注意它<b>不负责装配</b>：要装 http 工具需配合
         * {@link #httpEnabled(boolean)}（{@code --enable-http}），否则只当白名单用。
         */
        public Config httpAccess(HttpAccessPolicy policy) {
            this.httpAccess = policy;
            return this;
        }

        /** 便捷写法：按主机白名单设置策略，语义见 {@link HttpAccessPolicy#hosts}；同样需配合 {@link #httpEnabled(boolean)} 才装配 http 工具 */
        public Config httpHosts(String... hosts) {
            this.httpAccess = HttpAccessPolicy.hosts(hosts);
            return this;
        }

        /**
         * 装配 http 工具（对应 {@code --enable-http}）；不写它就不装 {@code http_get} /
         * {@code http_post}。单独开启而不给白名单时策略是 deny-all：工具在但全拒，
         * 直到用 {@link #httpAccess} / {@link #httpHosts} 放行
         */
        public Config httpEnabled(boolean httpEnabled) {
            this.httpEnabled = httpEnabled;
            return this;
        }

        public Config httpTimeoutMs(int httpTimeoutMs) {
            this.httpTimeoutMs = httpTimeoutMs;
            return this;
        }

        public Config httpMaxResponseBytes(int httpMaxResponseBytes) {
            this.httpMaxResponseBytes = httpMaxResponseBytes;
            return this;
        }

        /** 给浏览器单独的策略（不跟 http 工具共用白名单时用） */
        public Config browserAccess(HttpAccessPolicy policy) {
            this.browserAccess = policy;
            return this;
        }

        public Config browserTimeoutMs(int browserTimeoutMs) {
            this.browserTimeoutMs = browserTimeoutMs;
            return this;
        }

        /** 装配纯 CDP 浏览器工具 cdp_*，导航闸门复用 {@link #browserPolicy()} */
        public Config cdpBrowser(boolean cdpBrowser) {
            this.cdpBrowser = cdpBrowser;
            return this;
        }

        /** CDP 引擎用的 Chrome 可执行文件；空串 = 自动探测 */
        public Config cdpChrome(String chrome) {
            this.cdpChrome = chrome;
            return this;
        }

        /** CDP 引擎连的外部浏览器地址（http://host:9222 或 ws://...）；空串 = 本地拉起 Chrome */
        public Config cdpRemote(String remote) {
            this.cdpRemote = remote;
            return this;
        }

        public Config cdpHeadless(boolean headless) {
            this.cdpHeadless = headless;
            return this;
        }

        /**
         * 启用 {@code run_script} 并给定执行策略；传 null 表示不装配。
         *
         * <p>策略只管"哪个程序准跑"：沙箱、禁内联代码、环境清洗、超时杀树都在
         * 能力层，改不动。
         */
        public Config execPolicy(CommandPolicy policy) {
            this.execPolicy = policy;
            return this;
        }

        /**
         * 便捷写法：按程序名放行（语义见 {@link CommandPolicy#allowlist}）。
         * 第一个程序同时作为模型不写 {@code interpreter} 时的默认解释器。
         */
        public Config allowExec(String... programs) {
            this.execAllow.clear();
            for (String program : programs) {
                this.execAllow.add(program(program));
            }
            this.execPolicy = CommandPolicy.allowlist(
                    this.execAllow.toArray(new String[this.execAllow.size()]));
            return this;
        }

        /** 模型没写 interpreter 时用的默认解释器；默认取白名单第一个 */
        public Config execInterpreter(String interpreter) {
            this.execInterpreter = interpreter;
            return this;
        }

        public Config execTimeoutMs(long execTimeoutMs) {
            this.execTimeoutMs = execTimeoutMs;
            return this;
        }

        /**
         * 每次执行前挂起，等外部（网页控制台）点头。
         *
         * <p>只在已配置 {@link #execPolicy} 时有意义：人审不能替代白名单。
         */
        public Config execApprove(boolean execApprove) {
            this.execApprove = execApprove;
            return this;
        }

        /** 等多久没人点就自动拒绝，默认 {@value ApprovalBoard#DEFAULT_TIMEOUT_MS}ms */
        public Config execApproveTimeoutMs(long execApproveTimeoutMs) {
            this.execApproveTimeoutMs = execApproveTimeoutMs;
            return this;
        }

        /** 覆盖默认 system 指令（技能清单仍会追加在后面） */
        public Config system(String system) {
            this.system = system;
            return this;
        }

        /** 外部注入模型客户端；注入后由宿主负责关闭它 */
        public Config llm(LlmClient llm) {
            this.llm = llm;
            return this;
        }

        /** 自定义写审批关口；优先级高于 {@link #allowWrite(boolean)} */
        public Config approval(ApprovalGate approval) {
            this.approval = approval;
            return this;
        }

        /** 工作区初始化钩子：首次启动预置模板技能、素材文件等 */
        public Config initializer(WorkspaceInitializer initializer) {
            this.initializer = initializer;
            return this;
        }

        /** 追加一个业务工具（与内置的 fs/skill 工具并列注册） */
        public Config tool(Tool tool) {
            this.tools.add(tool);
            return this;
        }

        public int port() {
            return port;
        }

        public String host() {
            return host;
        }

        public Path root() {
            return root;
        }

        public Path memory() {
            return memory;
        }

        public Path skillsDir() {
            return skillsDir;
        }

        public String appId() {
            return appId;
        }

        public String baseUrl() {
            return baseUrl;
        }

        public String model() {
            return model;
        }

        /** 对外展示的模型名：外部注入的客户端用类名表示 */
        public String modelName() {
            return llm == null ? model : "custom(" + llm.getClass().getSimpleName() + ")";
        }

        public int maxSteps() {
            return maxSteps;
        }

        /** 单次响应输出上限；0 表示不下发，交给网关默认值 */
        public int maxTokens() {
            return maxTokens;
        }

        public boolean allowWrite() {
            return allowWrite;
        }

        public HttpAccessPolicy httpAccess() {
            return httpAccess;
        }

        public boolean httpEnabled() {
            return httpEnabled;
        }

        /**
         * 装配 http 工具用的实际策略：{@code null} = 连工具都不装（HttpKitPlugin 空转）。
         * 只有开了 {@link #httpEnabled(boolean)}（{@code --enable-http}）才会装配；
         * 开了但没给白名单时是 deny-all（工具在但全拒）
         */
        public HttpAccessPolicy httpPolicy() {
            if (!httpEnabled) {
                return null;
            }
            return httpAccess == null ? HttpAccessPolicy.denyAll() : httpAccess;
        }

        /** 装配了 http 工具但没有任何白名单：工具会挂上，但任何请求都过不了 */
        public boolean httpDenyAll() {
            return httpEnabled && httpAccess == null;
        }

        public int httpTimeoutMs() {
            return httpTimeoutMs;
        }

        public int httpMaxResponseBytes() {
            return httpMaxResponseBytes;
        }

        /** 实际生效的导航策略：单独配置 > http 白名单 > 拒绝一切 */
        public HttpAccessPolicy browserPolicy() {
            if (browserAccess != null) {
                return browserAccess;
            }
            return httpAccess == null ? HttpAccessPolicy.denyAll() : httpAccess;
        }

        /** 没有任何白名单可复用：工具虽然装了，但任何导航都过不了 */
        public boolean browserDenyAll() {
            return browserAccess == null && httpAccess == null;
        }

        public int browserTimeoutMs() {
            return browserTimeoutMs;
        }

        public boolean cdpBrowser() {
            return cdpBrowser;
        }

        public String cdpChrome() {
            return cdpChrome;
        }

        public String cdpRemote() {
            return cdpRemote;
        }

        public boolean cdpHeadless() {
            return cdpHeadless;
        }

        /** 生效的执行策略；null 表示不装配 run_script */
        public CommandPolicy execPolicy() {
            return execPolicy;
        }

        /** 白名单里的程序名（只读快照），供 /health 与 banner 展示 */
        public List<String> execAllowlist() {
            return Collections.unmodifiableList(new ArrayList<String>(execAllow));
        }

        /** 实际生效的默认解释器：显式配置 > 白名单第一个 > null（此时模型必须自己传） */
        public String execInterpreter() {
            if (execInterpreter != null && !execInterpreter.trim().isEmpty()) {
                return execInterpreter.trim();
            }
            return execAllow.isEmpty() ? null : execAllow.get(0);
        }

        public long execTimeoutMs() {
            return execTimeoutMs;
        }

        public boolean execApprove() {
            return execApprove;
        }

        public long execApproveTimeoutMs() {
            return execApproveTimeoutMs;
        }

        public String system() {
            return system;
        }

        public LlmClient llm() {
            return llm;
        }

        public ApprovalGate approval() {
            return approval;
        }

        public WorkspaceInitializer initializer() {
            return initializer;
        }

        public List<Tool> tools() {
            return tools;
        }

        public boolean help() {
            return help;
        }

        /** 配置上下文压缩策略（头尾保留 + 中间摘要）；传 null 等价于禁用 */
        public Config compaction(CompactionPolicy compaction) {
            this.compaction = compaction == null ? CompactionPolicy.disabled() : compaction;
            return this;
        }

        /** 观测模式：stats 帧与 final 汇总（历史文本字符数口径） */
        public boolean debug() {
            return debug;
        }

        public CompactionPolicy compaction() {
            return compaction;
        }

        /** 本次启动实际加载的配置文件路径；未加载配置文件时为 null */
        public Path configFile() {
            return configFile;
        }

    }

}
