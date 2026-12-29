package cordis.app;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cordis.agent.CompactionPolicy;

/**
 * {@link ServerConfig} 的命令行与 {@code cordis.config} 解析器（包内私有）。
 *
 * <p>优先级由高到低：命令行参数 → {@code cordis.config} → 环境变量 → 默认值。
 */
final class ConfigParser {

    private static final Logger LOG = LoggerFactory.getLogger(AgentServer.class);

    private ConfigParser() {
    }

    static ServerConfig parse(String[] args, Path cordisHome, Path workDir) {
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

        ServerConfig config = new ServerConfig();
        config.configFile(resolvedConfig);
        config.apiKey(env(AgentServer.ENV_API_KEY, null));
        config.baseUrl(env(AgentServer.ENV_BASE_URL, AgentServer.DEFAULT_BASE_URL));
        config.model(env(AgentServer.ENV_MODEL, AgentServer.DEFAULT_MODEL));
        String envMemory = env(AgentServer.ENV_MEMORY, null);
        if (envMemory != null) {
            config.memory(Paths.get(expandHome(envMemory)));
        }
        String maxTokens = env(AgentServer.ENV_MAX_TOKENS, null);
        config.maxTokens(maxTokens == null ? 0 : number(AgentServer.ENV_MAX_TOKENS, maxTokens));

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
                config.help(true);
            } else if ("--allow-write".equals(arg)) {
                config.allowWrite(true);
            } else if ("--debug".equals(arg)) {
                config.debug(true);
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
                config.httpEnabled(true);
            } else if ("--enable-cdp".equals(arg)) {
                config.cdpBrowser(true);
            } else if ("--cdp-chrome".equals(arg)) {
                config.cdpChrome(value(merged, ++i, arg));
            } else if ("--cdp-remote".equals(arg)) {
                config.cdpRemote(value(merged, ++i, arg).trim());
            } else if ("--cdp-headful".equals(arg)) {
                config.cdpHeadless(false);
                cdpHeadfulRequested = true;
            } else if ("--allow-exec".equals(arg)) {
                allowedPrograms.add(normalizeProgram(value(merged, ++i, arg)));
            } else if ("--exec-timeout".equals(arg)) {
                config.execTimeoutMs(number(arg, value(merged, ++i, arg)));
            } else if ("--exec-approve".equals(arg)) {
                config.execApprove(true);
            } else if ("--port".equals(arg)) {
                config.port(number(arg, value(merged, ++i, arg)));
            } else if ("--bind".equals(arg)) {
                config.host(value(merged, ++i, arg));
            } else if ("--root".equals(arg)) {
                config.root(Paths.get(expandHome(value(merged, ++i, arg))));
            } else if ("--memory".equals(arg)) {
                config.memory(Paths.get(expandHome(value(merged, ++i, arg))));
            } else if ("--skills".equals(arg)) {
                config.skillsDir(Paths.get(expandHome(value(merged, ++i, arg))));
            } else if ("--max-steps".equals(arg)) {
                config.maxSteps(number(arg, value(merged, ++i, arg)));
            } else if ("--max-tokens".equals(arg)) {
                config.maxTokens(number(arg, value(merged, ++i, arg)));
            } else if ("--model".equals(arg)) {
                config.model(value(merged, ++i, arg));
            } else if ("--base-url".equals(arg)) {
                config.baseUrl(value(merged, ++i, arg));
            } else {
                throw new IllegalArgumentException("unknown option: " + arg);
            }
        }
        if (!allowedHosts.isEmpty()) {
            config.httpHosts(allowedHosts.toArray(new String[allowedHosts.size()]));
        }
        if (!allowedPrograms.isEmpty()) {
            config.allowExec(allowedPrograms.toArray(new String[allowedPrograms.size()]));
        }
        if (config.execApprove() && config.execPolicy() == null) {
            throw new IllegalArgumentException("--exec-approve 需要至少一个 --allow-exec："
                    + "审批只在白名单内部生效，不会自己放开程序");
        }
        if (!config.cdpRemote().isEmpty() && !config.cdpChrome().isEmpty()) {
            throw new IllegalArgumentException("--cdp-remote 与 --cdp-chrome 不能同时使用："
                    + "前者连外部浏览器，后者启动本地 Chrome");
        }
        if (!config.cdpRemote().isEmpty() && cdpHeadfulRequested) {
            throw new IllegalArgumentException("--cdp-remote 与 --cdp-headful 不能同时使用："
                    + "远程浏览器有没有界面由对端决定");
        }
        config.compaction(noCompact
                ? CompactionPolicy.disabled()
                : new CompactionPolicy(compactKeepHead, compactKeepTail,
                        compactTriggerTurns, compactTriggerChars));
        return config;
    }

    /**
     * 归一化 {@code --allow-exec} 的值：只看最后一段文件名（{@code /usr/bin/python3} →
     * {@code python3}），并拒掉 {@code *}。
     */
    static String normalizeProgram(String text) {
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

    private static Path resolveConfigFile(String explicitConfig, Path cordisHome, Path workDir) {
        String chosen = explicitConfig;
        if (chosen == null || chosen.trim().isEmpty()) {
            chosen = env(AgentServer.ENV_CONFIG, null);
        }
        if (chosen != null && !chosen.trim().isEmpty()) {
            Path path = Paths.get(expandHome(chosen.trim()));
            if (!Files.isRegularFile(path)) {
                throw new IllegalArgumentException("配置文件不存在：" + path);
            }
            return path;
        }
        if (cordisHome != null) {
            Path inHome = cordisHome.resolve(AgentServer.DEFAULT_CONFIG_FILE);
            if (Files.isRegularFile(inHome)) {
                return inHome;
            }
        }
        if (workDir != null) {
            Path inWork = workDir.resolve(AgentServer.DEFAULT_CONFIG_FILE);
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

}
