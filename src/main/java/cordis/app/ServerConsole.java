package cordis.app;

import cordis.agent.AgentPlugin;
import cordis.agent.CompactionPolicy;
import cordis.http.HttpAccessPolicy;
import cordis.shell.ApprovalBoard;
import cordis.shell.CommandPolicy;
import cordis.shell.ShellService;

/**
 * {@link AgentServer} 的控制台启动 banner 与 {@code --help} 用法输出（包内私有）。
 */
final class ServerConsole {

    private ServerConsole() {
    }

    static void printBanner(AgentServer server) {
        ServerConfig config = server.config();
        System.out.println("[agent-server] listening on http://"
                + config.host() + ":" + server.port());
        if (config.configFile() != null) {
            System.out.println("[agent-server] config: "
                    + config.configFile().toAbsolutePath().normalize()
                    + "（命令行参数优先）");
        }
        System.out.println("[agent-server] workspace: "
                + config.root().toAbsolutePath());
        System.out.println("[agent-server] memory: "
                + server.memoryPath()
                + (server.legacyMemoryInWorkspace()
                        ? "（沿用工作区内旧库，已禁止文件工具改删；可改用 --memory 移出工作区）"
                        : "（SQLite；问答主干跨重启可续接，工具过程只存档不重发）"));
        System.out.println("[agent-server] model: " + server.activeModelName());
        if (!server.isAuthReady()) {
            System.out.println("[agent-server] auth: 待录入（未设置 " + AgentServer.ENV_API_KEY
                    + "，请在网页控制台弹窗录入 API Key；仅存进程内存，不落盘）");
            if (!isLoopback(config.host())) {
                System.out.println("[agent-server] ⚠ 绑定了非回环地址 " + config.host()
                        + "：当前无鉴权，建议优先绑定 127.0.0.1 或通过环境变量提供凭证");
            }
        }
        System.out.println("[agent-server] write: "
                + (config.approval() != null ? "custom gate"
                        : (config.allowWrite() ? "allowed (--allow-write)"
                                : "denied (只读；需要写入时加 --allow-write)")));
        System.out.println("[agent-server] skills: " + server.skillCount()
                + "  tools: " + server.visibleTools().size());
        System.out.println("[agent-server] debug: " + (config.debug()
                ? "on（SSE stats 帧 + final 汇总）" : "off（--debug 开启观测）"));
        CompactionPolicy compaction = config.compaction();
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
        HttpAccessPolicy httpPolicy = config.httpPolicy();
        String httpLine;
        if (httpPolicy == null) {
            httpLine = config.httpAccess() != null
                    ? "off (已有白名单，但需 --enable-http 才装配 http 工具；白名单对浏览器仍生效)"
                    : "off (用 --enable-http 启用；--allow-host 只提供白名单)";
        } else if (config.httpDenyAll()) {
            httpLine = "on (无白名单：所有请求都会被拒，用 --allow-host 放行)";
        } else if (httpPolicy.open()) {
            httpLine = "on (全部主机放行 —— 模型可访问任意 http/https 地址，仅建议本地调试)";
        } else {
            httpLine = "on (白名单逐跳校验)";
        }
        System.out.println("[agent-server] http tools: " + httpLine);
        if (config.cdpBrowser()) {
            HttpAccessPolicy cdpPolicy = config.browserPolicy();
            String remote = config.cdpRemote();
            String prefix = remote.isEmpty() ? "" : "远程浏览器 " + remote + "；";
            String cdpLine;
            if (config.browserDenyAll()) {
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
        CommandPolicy execPolicy = config.execPolicy();
        if (execPolicy == null) {
            System.out.println("[agent-server] exec: off (用 --allow-exec <program> 放行后启用"
                    + " run_script——它能在工作区内跑脚本，是本服务唯一能写到工作区外的能力)");
        } else {
            ShellService shell = server.context() == null ? null : server.context().get("shell");
            String tree = shell == null || !shell.canKillProcessTree()
                    ? "；⚠ 无法清理整棵进程树（超时只杀直接子进程）" : "";
            System.out.println("[agent-server] exec: on (allowlist="
                    + config.execAllowlist() + ", 默认解释器="
                    + config.execInterpreter() + ", timeout="
                    + config.execTimeoutMs() + "ms" + tree + ")");
            ApprovalBoard approvals = server.approvals();
            if (approvals != null) {
                System.out.println("[agent-server] exec approval: on (网页控制台确认；"
                        + "超时 " + approvals.timeoutMs() + "ms 后自动拒绝)");
                if (!isLoopback(config.host())) {
                    System.out.println("[agent-server] ⚠ 绑定了非回环地址 " + config.host()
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
                    + config.root().toAbsolutePath().resolve("skills")
                    + "/<名字>/SKILL.md，重启后出现在 system 清单里");
        }
        System.out.println();
        System.out.println("网页控制台： http://" + browseHost(config.host()) + ":"
                + server.port() + "/");
        System.out.println();
        System.out.println("试试：");
        System.out.println("  java -jar target/cordis-agent.jar cli");
        System.out.println("  或 curl -s -X POST http://" + config.host() + ":"
                + server.port() + "/chat \\");
        System.out.println("       -H 'Content-Type: application/json' \\");
        System.out.println("       -d '{\"message\":\"看一下工作区有哪些文件\"}'");
        System.out.println("Ctrl-C 退出");
    }

    static void printUsage() {
        System.out.println("用法: cordis.app.AgentServer [选项]");
        System.out.println();
        System.out.println("  --port <n>        监听端口，默认 " + AgentServer.DEFAULT_PORT
                + "（0 = 系统分配）");
        System.out.println("  --bind <host>     绑定地址，默认 " + AgentServer.DEFAULT_HOST);
        System.out.println("  --root <dir>      工作区目录，默认 ./agent-workspace");
        System.out.println("  --memory <file>   SQLite 记忆库路径，默认 ~/.cordis/workspaces/<工作区>-<hash>/memory.db"
                + "（老工作区已存在 <root>/memory.db 时自动沿用；也可用 " + AgentServer.ENV_MEMORY + " 指定）");
        System.out.println("  --skills <dir>    技能目录，默认 <root>/skills");
        System.out.println("  --max-steps <n>   单次对话的模型轮数上限，默认 "
                + AgentPlugin.DEFAULT_MAX_STEPS
                + "（打满后强制收尾：不带工具再问一次出总结）");
        System.out.println("  --max-tokens <n>  单次响应的输出上限（max_tokens），默认 0 = 不下发、"
                + "由网关决定；模型写大文件被截断时调大（如 8192）");
        System.out.println("  --model <name>    模型名，默认 " + AgentServer.DEFAULT_MODEL);
        System.out.println("  --base-url <url>  OpenAI 兼容网关地址，默认 " + AgentServer.DEFAULT_BASE_URL
                + "（也可用环境变量 " + AgentServer.ENV_BASE_URL + " 覆盖）");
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
                + "（也可用环境变量 " + AgentServer.ENV_CDP_CHROME + "）");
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
        System.out.println("                    <cordis.home>/" + AgentServer.DEFAULT_CONFIG_FILE
                + " 或 ./" + AgentServer.DEFAULT_CONFIG_FILE
                + "；也可用 " + AgentServer.ENV_CONFIG + " 指定）");
        System.out.println("  --no-config       忽略配置文件（不自动加载 "
                + AgentServer.DEFAULT_CONFIG_FILE + "）");
        System.out.println("  --help            显示本帮助");
        System.out.println();
        System.out.println("凭证只从环境变量读：" + AgentServer.ENV_API_KEY + " / "
                + AgentServer.ENV_BASE_URL + " / " + AgentServer.ENV_MODEL + " / "
                + AgentServer.ENV_MAX_TOKENS);
    }

    /** 监听 0.0.0.0 / :: 时打印回环地址——通配地址点不进浏览器 */
    private static String browseHost(String host) {
        if ("0.0.0.0".equals(host) || "::".equals(host) || "[::]".equals(host)) {
            return "127.0.0.1";
        }
        return host;
    }

    private static boolean isLoopback(String host) {
        return "127.0.0.1".equals(host) || "::1".equals(host) || "[::1]".equals(host)
                || "localhost".equalsIgnoreCase(host);
    }

}
