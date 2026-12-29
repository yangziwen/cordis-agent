package cordis.app;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import cordis.agent.AgentPlugin;
import cordis.agent.CompactionPolicy;
import cordis.agent.LlmClient;
import cordis.agent.Tool;
import cordis.fs.ApprovalGate;
import cordis.http.HttpAccessPolicy;
import cordis.shell.ApprovalBoard;
import cordis.shell.CommandPolicy;
import cordis.shell.ShellService;

/**
 * {@link AgentServer} 的服务配置。除 {@code apiKey} 需显式提供（或在页面弹窗录入）外，其余字段均有可用默认值，
 * 支持链式设置。
 *
 * <p>命令行入口用 {@link #parse(String[])} 组装（同时自动合并 {@code cordis.config}）；
 * 嵌入宿主直接 {@code new ServerConfig()} 按需链式配置。
 */
public final class ServerConfig {

    private int port = AgentServer.DEFAULT_PORT;

    private String host = AgentServer.DEFAULT_HOST;

    private Path root = Paths.get("agent-workspace");

    private Path memory;

    private Path skillsDir;

    private String apiKey;

    private String baseUrl = AgentServer.DEFAULT_BASE_URL;

    private String model = AgentServer.DEFAULT_MODEL;

    private int maxSteps = AgentPlugin.DEFAULT_MAX_STEPS;

    /** 单次响应输出上限；0 = 不下发，由网关默认值决定（见 {@link AgentServer#ENV_MAX_TOKENS}） */
    private int maxTokens;

    private boolean allowWrite;

    private HttpAccessPolicy httpAccess;

    private boolean httpEnabled;

    private int httpTimeoutMs = 15000;

    private int httpMaxResponseBytes = 65536;

    private HttpAccessPolicy browserAccess;

    private int browserTimeoutMs = 20000;

    private boolean cdpBrowser;

    private String cdpChrome = "";

    private String cdpRemote = "";

    private boolean cdpHeadless = true;

    private CommandPolicy execPolicy;

    private final List<String> execAllow = new ArrayList<String>();

    private String execInterpreter;

    private long execTimeoutMs = ShellService.DEFAULT_TIMEOUT_MS;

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

    public static ServerConfig parse(String[] args) {
        String homeProp = System.getProperty(AgentServer.PROP_HOME);
        Path home = (homeProp == null || homeProp.trim().isEmpty())
                ? null : Paths.get(homeProp.trim());
        return parse(args, home, Paths.get(""));
    }

    static ServerConfig parse(String[] args, Path cordisHome, Path workDir) {
        return ConfigParser.parse(args, cordisHome, workDir);
    }

    public ServerConfig port(int port) {
        this.port = port;
        return this;
    }

    public ServerConfig host(String host) {
        this.host = host;
        return this;
    }

    public ServerConfig root(Path root) {
        this.root = root;
        return this;
    }

    /** 显式指定 SQLite 记忆库文件路径；传 null 则使用默认按工作区分隔的外部路径 */
    public ServerConfig memory(Path memory) {
        this.memory = memory;
        return this;
    }

    public ServerConfig skillsDir(Path skillsDir) {
        this.skillsDir = skillsDir;
        return this;
    }

    public ServerConfig apiKey(String apiKey) {
        this.apiKey = apiKey;
        return this;
    }

    public ServerConfig baseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
        return this;
    }

    public ServerConfig model(String model) {
        this.model = model;
        return this;
    }

    public ServerConfig maxSteps(int maxSteps) {
        this.maxSteps = maxSteps;
        return this;
    }

    public ServerConfig maxTokens(int maxTokens) {
        this.maxTokens = maxTokens;
        return this;
    }

    /** 放行一切文件写入；等价于 {@code approval(request -> true)} */
    public ServerConfig allowWrite(boolean allowWrite) {
        this.allowWrite = allowWrite;
        return this;
    }

    public ServerConfig httpAccess(HttpAccessPolicy policy) {
        this.httpAccess = policy;
        return this;
    }

    public ServerConfig httpHosts(String... hosts) {
        this.httpAccess = HttpAccessPolicy.hosts(hosts);
        return this;
    }

    public ServerConfig httpEnabled(boolean httpEnabled) {
        this.httpEnabled = httpEnabled;
        return this;
    }

    public ServerConfig httpTimeoutMs(int httpTimeoutMs) {
        this.httpTimeoutMs = httpTimeoutMs;
        return this;
    }

    public ServerConfig httpMaxResponseBytes(int httpMaxResponseBytes) {
        this.httpMaxResponseBytes = httpMaxResponseBytes;
        return this;
    }

    public ServerConfig browserAccess(HttpAccessPolicy policy) {
        this.browserAccess = policy;
        return this;
    }

    public ServerConfig browserTimeoutMs(int browserTimeoutMs) {
        this.browserTimeoutMs = browserTimeoutMs;
        return this;
    }

    public ServerConfig cdpBrowser(boolean cdpBrowser) {
        this.cdpBrowser = cdpBrowser;
        return this;
    }

    public ServerConfig cdpChrome(String chrome) {
        this.cdpChrome = chrome;
        return this;
    }

    public ServerConfig cdpRemote(String remote) {
        this.cdpRemote = remote;
        return this;
    }

    public ServerConfig cdpHeadless(boolean headless) {
        this.cdpHeadless = headless;
        return this;
    }

    public ServerConfig execPolicy(CommandPolicy policy) {
        this.execPolicy = policy;
        return this;
    }

    public ServerConfig allowExec(String... programs) {
        this.execAllow.clear();
        for (String program : programs) {
            this.execAllow.add(ConfigParser.normalizeProgram(program));
        }
        this.execPolicy = CommandPolicy.allowlist(
                this.execAllow.toArray(new String[this.execAllow.size()]));
        return this;
    }

    public ServerConfig execInterpreter(String interpreter) {
        this.execInterpreter = interpreter;
        return this;
    }

    public ServerConfig execTimeoutMs(long execTimeoutMs) {
        this.execTimeoutMs = execTimeoutMs;
        return this;
    }

    public ServerConfig execApprove(boolean execApprove) {
        this.execApprove = execApprove;
        return this;
    }

    public ServerConfig execApproveTimeoutMs(long execApproveTimeoutMs) {
        this.execApproveTimeoutMs = execApproveTimeoutMs;
        return this;
    }

    public ServerConfig system(String system) {
        this.system = system;
        return this;
    }

    public ServerConfig llm(LlmClient llm) {
        this.llm = llm;
        return this;
    }

    public ServerConfig approval(ApprovalGate approval) {
        this.approval = approval;
        return this;
    }

    public ServerConfig initializer(WorkspaceInitializer initializer) {
        this.initializer = initializer;
        return this;
    }

    public ServerConfig tool(Tool tool) {
        this.tools.add(tool);
        return this;
    }

    public ServerConfig debug(boolean debug) {
        this.debug = debug;
        return this;
    }

    /** 配置上下文压缩策略（头尾保留 + 中间摘要）；传 null 等价于禁用 */
    public ServerConfig compaction(CompactionPolicy compaction) {
        this.compaction = compaction == null ? CompactionPolicy.disabled() : compaction;
        return this;
    }

    void help(boolean help) {
        this.help = help;
    }

    void configFile(Path configFile) {
        this.configFile = configFile;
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

    public String apiKey() {
        return apiKey;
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

    public HttpAccessPolicy httpPolicy() {
        if (!httpEnabled) {
            return null;
        }
        return httpAccess == null ? HttpAccessPolicy.denyAll() : httpAccess;
    }

    public boolean httpDenyAll() {
        return httpEnabled && httpAccess == null;
    }

    public int httpTimeoutMs() {
        return httpTimeoutMs;
    }

    public int httpMaxResponseBytes() {
        return httpMaxResponseBytes;
    }

    public HttpAccessPolicy browserPolicy() {
        if (browserAccess != null) {
            return browserAccess;
        }
        return httpAccess == null ? HttpAccessPolicy.denyAll() : httpAccess;
    }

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

    public CommandPolicy execPolicy() {
        return execPolicy;
    }

    public List<String> execAllowlist() {
        return Collections.unmodifiableList(new ArrayList<String>(execAllow));
    }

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
