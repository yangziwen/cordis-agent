package cordis.app;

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
        AgentServer.Config cfg = AgentServer.Config.parse(new String[0]);
        assertEquals(AgentServer.DEFAULT_PORT, cfg.port());
        assertEquals(AgentServer.DEFAULT_HOST, cfg.host());
        assertEquals(64, cfg.maxSteps());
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
        AgentServer.Config noCompact = AgentServer.Config.parse(new String[]{"--no-compact"});
        assertFalse(noCompact.compaction().enabled());

        // --exec-approve 缺少 --allow-exec
        expectIllegalArg(new String[]{"--exec-approve"}, "--allow-exec");

        // --allow-exec 不允许 '*'
        expectIllegalArg(new String[]{"--allow-exec", "*"}, "*");

        // --cdp-remote 与 --cdp-chrome / --cdp-headful 互斥
        expectIllegalArg(new String[]{"--cdp-remote", "http://127.0.0.1:9222",
                "--cdp-chrome", "/usr/bin/chrome"}, "--cdp-chrome");
        expectIllegalArg(new String[]{"--cdp-remote", "http://127.0.0.1:9222",
                "--cdp-headful"}, "--cdp-headful");

        // 未知参数
        expectIllegalArg(new String[]{"--no-such-flag"}, "unknown option");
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
