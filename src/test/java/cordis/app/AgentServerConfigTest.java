package cordis.app;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

import cordis.agent.CompactionPolicy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link AgentServer.Config#parse(String[])} 与 {@link AgentServer#defaultExternalMemoryPath(Path)}
 * 纯逻辑单测：不启动 HTTP 服务，专守 CLI 参数解析、互斥校验与外部记忆路径确定性。
 */
public class AgentServerConfigTest {

    @Test
    public void defaultsAreSafeAndConsistent() {
        AgentServer.Config cfg = AgentServer.Config.parse(new String[]{"--no-config"});
        assertEquals(AgentServer.DEFAULT_PORT, cfg.port());
        assertEquals(AgentServer.DEFAULT_HOST, cfg.host());
        assertEquals(64, cfg.maxSteps());
        assertNull(cfg.configFile());
        assertFalse(cfg.allowWrite());
        assertFalse(cfg.debug());
        assertFalse(cfg.httpEnabled());
        assertNull(cfg.httpPolicy());
        assertFalse(cfg.cdpBrowser());
        assertNull(cfg.execPolicy());
        assertNull(cfg.memory());
        assertTrue(cfg.compaction().enabled());
        assertEquals(CompactionPolicy.DEFAULT_KEEP_HEAD, cfg.compaction().keepHeadTurns);
        assertEquals(CompactionPolicy.DEFAULT_KEEP_TAIL, cfg.compaction().keepTailTurns);
        assertEquals(CompactionPolicy.DEFAULT_TRIGGER_TURNS, cfg.compaction().triggerTurns);
        assertEquals(CompactionPolicy.DEFAULT_TRIGGER_CHARS, cfg.compaction().triggerChars);
    }

    @Test
    public void parsesAllCoreOptionsAndNormalizesExecProgram() {
        AgentServer.Config cfg = AgentServer.Config.parse(new String[]{
                "--no-config",
                "--port", "9090",
                "--bind", "0.0.0.0",
                "--root", "/tmp/ws-a",
                "--memory", "/tmp/shared.db",
                "--skills", "/tmp/skills",
                "--allow-write",
                "--debug",
                "--enable-http",
                "--allow-host", "api.example.com",
                "--allow-host", "*.corp.com",
                "--enable-cdp",
                "--allow-exec", "/usr/bin/python3",
                "--exec-timeout", "15000",
                "--exec-approve",
                "--compact-keep-head", "2",
                "--compact-keep-tail", "6",
                "--compact-trigger-turns", "20",
                "--compact-trigger-chars", "80000",
                "--max-steps", "12",
                "--max-tokens", "4096",
                "--model", "custom-model",
                "--base-url", "https://api.example.com/v1"
        });

        assertEquals(9090, cfg.port());
        assertEquals("0.0.0.0", cfg.host());
        assertEquals(Paths.get("/tmp/ws-a"), cfg.root());
        assertEquals(Paths.get("/tmp/shared.db"), cfg.memory());
        assertEquals(Paths.get("/tmp/skills"), cfg.skillsDir());
        assertTrue(cfg.allowWrite());
        assertTrue(cfg.debug());
        assertTrue(cfg.httpEnabled());
        assertTrue(cfg.cdpBrowser());
        assertTrue(cfg.execApprove());
        assertEquals(15000L, cfg.execTimeoutMs());
        assertEquals(1, cfg.execAllowlist().size());
        assertEquals("python3", cfg.execAllowlist().get(0));
        assertEquals("python3", cfg.execInterpreter());
        assertEquals(2, cfg.compaction().keepHeadTurns);
        assertEquals(6, cfg.compaction().keepTailTurns);
        assertEquals(20, cfg.compaction().triggerTurns);
        assertEquals(80000, cfg.compaction().triggerChars);
        assertEquals(12, cfg.maxSteps());
        assertEquals(4096, cfg.maxTokens());
        assertEquals("custom-model", cfg.model());
        assertEquals("https://api.example.com/v1", cfg.baseUrl());
    }

    @Test
    public void enforcesMutualExclusionsAndGuards() {
        // --no-compact 关闭压缩
        AgentServer.Config noCompact = AgentServer.Config.parse(
                new String[]{"--no-config", "--no-compact"});
        assertFalse(noCompact.compaction().enabled());

        // --exec-approve 缺少 --allow-exec
        expectIllegalArg(new String[]{"--no-config", "--exec-approve"}, "--allow-exec");

        // --allow-exec 不允许 '*'
        expectIllegalArg(new String[]{"--no-config", "--allow-exec", "*"}, "*");

        // --cdp-remote 与 --cdp-chrome / --cdp-headful 互斥
        expectIllegalArg(new String[]{"--no-config", "--cdp-remote", "http://127.0.0.1:9222",
                "--cdp-chrome", "/usr/bin/chrome"}, "--cdp-chrome");
        expectIllegalArg(new String[]{"--no-config", "--cdp-remote", "http://127.0.0.1:9222",
                "--cdp-headful"}, "--cdp-headful");

        // 未知参数
        expectIllegalArg(new String[]{"--no-config", "--no-such-flag"}, "unknown option");

        // 显式指定不存在的配置文件
        expectIllegalArg(new String[]{"--config", "/no/such/cordis-test.config"}, "配置文件不存在");

        // --help 跳过配置文件加载（即使显式指定了不存在的配置文件也不阻碍打印帮助）
        AgentServer.Config helpCfg = AgentServer.Config.parse(
                new String[]{"--config", "/no/such/cordis-test.config", "--help"});
        assertTrue(helpCfg.help());
    }

    @Test
    public void loadsConfigFileAndLetsCliOverride() throws Exception {
        Path dir = Files.createTempDirectory("cordis-cfg-test-");
        Path file = dir.resolve("custom.config");
        String content = "\uFEFF# 注释行\r\n"
                + "port = 9001\r\n"
                + "bind = 0.0.0.0\r\n"
                + "root = ~/cordis-ws-test\r\n"
                + "memory = ~/.cordis/custom-test.db\r\n"
                + "model = deepseek-chat\r\n"
                + "max-steps = 48\r\n"
                + "max-tokens = 32000\r\n"
                + "allow-host = api.example.com, *.corp.com\r\n"
                + "enable-http = true\r\n"
                + "enable-cdp = on\r\n"
                + "allow-write = yes\r\n"
                + "allow-exec = python3, sh\r\n"
                + "exec-approve = 1\r\n"
                + "debug = false\r\n"
                + "no-compact = off\r\n"
                + "compact-trigger-turns = 40\r\n"
                + "unknown-key = ignored\r\n";
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));

        // 命令行覆盖 port 与 model，并开启 debug
        AgentServer.Config cfg = AgentServer.Config.parse(new String[]{
                "--config", file.toString(),
                "--port", "9099",
                "--model", "override-model",
                "--debug"
        });
        assertEquals(file, cfg.configFile());
        assertEquals(9099, cfg.port());
        assertEquals("0.0.0.0", cfg.host());
        assertEquals("override-model", cfg.model());
        assertEquals(48, cfg.maxSteps());
        assertEquals(32000, cfg.maxTokens());
        assertTrue(cfg.httpEnabled());
        assertFalse(cfg.httpDenyAll());
        assertTrue(cfg.cdpBrowser());
        assertTrue(cfg.allowWrite());
        assertEquals(2, cfg.execAllowlist().size());
        assertEquals("python3", cfg.execAllowlist().get(0));
        assertEquals("sh", cfg.execAllowlist().get(1));
        assertTrue(cfg.execApprove());
        assertTrue(cfg.debug());
        assertTrue(cfg.compaction().enabled());
        assertEquals(40, cfg.compaction().triggerTurns);

        String userHome = System.getProperty("user.home");
        assertEquals(Paths.get(userHome, "cordis-ws-test"), cfg.root());
        assertEquals(Paths.get(userHome, ".cordis", "custom-test.db"), cfg.memory());

        // --no-config 抑制 --config
        AgentServer.Config suppressed = AgentServer.Config.parse(new String[]{
                "--config", file.toString(), "--no-config"
        });
        assertNull(suppressed.configFile());
        assertEquals(AgentServer.DEFAULT_PORT, suppressed.port());
        assertFalse(suppressed.allowWrite());
    }

    @Test
    public void autoDiscoversConfigFromHomeBeforeWorkDir() throws Exception {
        Path homeDir = Files.createTempDirectory("cordis-home-");
        Path workDir = Files.createTempDirectory("cordis-work-");
        Path workCfg = workDir.resolve(AgentServer.DEFAULT_CONFIG_FILE);
        Files.write(workCfg, "port = 8801\n".getBytes(StandardCharsets.UTF_8));

        // home 下没有配置时，命中 workDir/cordis.config
        AgentServer.Config fromWork = AgentServer.Config.parse(new String[0], homeDir, workDir);
        assertEquals(workCfg, fromWork.configFile());
        assertEquals(8801, fromWork.port());

        // home 下存在配置时，优先命中 home/cordis.config
        Path homeCfg = homeDir.resolve(AgentServer.DEFAULT_CONFIG_FILE);
        Files.write(homeCfg, "port = 8802\n".getBytes(StandardCharsets.UTF_8));
        AgentServer.Config fromHome = AgentServer.Config.parse(new String[0], homeDir, workDir);
        assertEquals(homeCfg, fromHome.configFile());
        assertEquals(8802, fromHome.port());

        // --no-config 跳过两处自动发现
        AgentServer.Config ignored = AgentServer.Config.parse(
                new String[]{"--no-config"}, homeDir, workDir);
        assertNull(ignored.configFile());
        assertEquals(AgentServer.DEFAULT_PORT, ignored.port());
    }

    @Test
    public void defaultExternalMemoryPathIsDeterministicAndDistinctPerWorkspace() {
        Path wsA1 = Paths.get("/tmp/projects/alpha/app");
        Path wsA2 = Paths.get("/tmp/projects/beta/app");
        Path wsSpecial = Paths.get("/tmp/my workspace @1");

        Path memA1 = AgentServer.defaultExternalMemoryPath(wsA1);
        Path memA1Again = AgentServer.defaultExternalMemoryPath(wsA1);
        Path memA2 = AgentServer.defaultExternalMemoryPath(wsA2);
        Path memSpecial = AgentServer.defaultExternalMemoryPath(wsSpecial);

        // 同一路径稳定命中同一文件
        assertEquals(memA1, memA1Again);
        assertEquals("memory.db", memA1.getFileName().toString());
        assertTrue(memA1.toString().contains(".cordis"));
        assertTrue(memA1.toString().contains("workspaces"));

        // 目录同名但父路径不同 → hash 区分开，互不碰撞
        assertNotEquals(memA1, memA2);
        assertTrue(memA1.getParent().getFileName().toString().startsWith("app-"));
        assertTrue(memA2.getParent().getFileName().toString().startsWith("app-"));

        // 特殊字符被清洗，只保留安全目录名
        String sanitizedDir = memSpecial.getParent().getFileName().toString();
        assertTrue(sanitizedDir.matches("[a-zA-Z0-9._-]+-[0-9a-f]{8}"));
    }

    private static void expectIllegalArg(String[] args, String expectedText) {
        try {
            AgentServer.Config.parse(args);
            fail("expected IllegalArgumentException containing: " + expectedText);
        } catch (IllegalArgumentException e) {
            assertTrue("unexpected message: " + e.getMessage(),
                    e.getMessage().contains(expectedText));
        }
    }

}
