package cordis.agent.kit;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import cordis.agent.LlmClient;
import cordis.agent.LlmReply;
import cordis.agent.MemoryPlugin;
import cordis.agent.Tool;
import cordis.agent.ToolService;
import cordis.core.Context;
import cordis.core.Fiber;
import cordis.fs.ApprovalGate;
import cordis.fs.FileSystemPlugin;
import cordis.http.HttpAccessPolicy;
import cordis.shell.CommandPolicy;
import cordis.skill.SkillPlugin;
import cordis.sqlite.SqlitePlugin;
import cordis.util.Maps;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Kit 套装与工具适配层单测：{@link AgentKitPlugin} 整体装配与级联卸载、
 * {@link HttpKitPlugin} / {@link ShellKitPlugin} 按 policy 空转与装配、
 * {@code run_script} 拒绝转 JSON 与 {@code use_skill} 窗口续读/自纠错提示。
 */
public class KitAndToolAdaptersTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Context root;

    @After
    public void tearDown() {
        if (root != null) {
            root.scheduler.shutdown();
        }
    }

    @Test
    public void agentKitHttpKitShellKitAndToolAdapterContracts() throws Exception {
        Path ws = tmp.newFolder("kit-ws").toPath();
        Path skillsDir = ws.resolve("skills");
        Path demoSkill = skillsDir.resolve("report");
        Files.createDirectories(demoSkill);
        Files.write(demoSkill.resolve("skill.json"),
                "{\"description\":\"周报格式规范\"}".getBytes(StandardCharsets.UTF_8));
        Files.write(demoSkill.resolve("SKILL.md"),
                "ABCDEFGHIJKLMNOPQRSTUVWXYZ".getBytes(StandardCharsets.UTF_8));
        Files.write(ws.resolve("hello.sh"), "echo kit-ok\n".getBytes(StandardCharsets.UTF_8));

        root = Context.root();
        root.registry.use(FileSystemPlugin.INSTANCE,
                Maps.of("root", ws.toString(), "approval", ApprovalGate.denyAll())).await().join();
        root.registry.use(SkillPlugin.INSTANCE,
                Maps.of("root", skillsDir.toString(), "maxLoadBytes", 10)).await().join();
        root.registry.use(SqlitePlugin.INSTANCE, Maps.of("url", "jdbc:sqlite::memory:"))
                .await().join();
        root.registry.use(MemoryPlugin.INSTANCE, Maps.of()).await().join();

        LlmClient stub = (h, t, s) -> LlmReply.answer("ok");
        Fiber agentKit = root.registry.use(AgentKitPlugin.INSTANCE, Maps.of("llm", stub));
        agentKit.await().join();

        ToolService tools = root.get("agent.tools");
        assertNotNull(root.get("agent"));
        assertNotNull(root.get("sessions"));
        List<String> baseNames = toolNames(tools);
        assertTrue(baseNames.contains("read_file"));
        assertTrue(baseNames.contains("use_skill"));

        // 1) policy 为 null 时，HttpKit / ShellKit 空转，不装配工具也不装服务
        root.registry.use(HttpKitPlugin.INSTANCE, Maps.of("policy", null)).await().join();
        root.registry.use(ShellKitPlugin.INSTANCE, Maps.of("root", ws.toString(), "policy", null))
                .await().join();
        assertNull(root.get("http"));
        assertNull(root.get("shell"));
        assertFalse(toolNames(tools).contains("http_get"));
        assertFalse(toolNames(tools).contains("run_script"));

        // 2) 给出 policy 后，两套 kit 才把服务与工具一并装上
        Fiber httpKit = root.registry.use(HttpKitPlugin.INSTANCE,
                Maps.of("policy", HttpAccessPolicy.hosts("127.0.0.1")));
        httpKit.await().join();
        Fiber shellKit = root.registry.use(ShellKitPlugin.INSTANCE, Maps.of(
                "root", ws.toString(),
                "policy", CommandPolicy.allowlist("sh"),
                "interpreter", "sh"));
        shellKit.await().join();
        assertTrue(toolNames(tools).contains("http_get"));
        assertTrue(toolNames(tools).contains("http_post"));
        assertTrue(toolNames(tools).contains("run_script"));

        // 3) RunScriptTool：正常执行、策略拒绝转 denied=true JSON、内联代码转 denied=false JSON
        Tool runScript = findTool(tools, "run_script");
        JsonNode ran = JSON.readTree(runScript.run("{\"script\":\"hello.sh\"}"));
        assertTrue(ran.path("succeeded").asBoolean());
        assertTrue(ran.path("stdout").asText().contains("kit-ok"));

        JsonNode denied = JSON.readTree(runScript.run("{\"script\":\"hello.sh\",\"interpreter\":\"python3\"}"));
        assertTrue(denied.path("denied").asBoolean());
        assertTrue(denied.has("hint"));

        JsonNode inline = JSON.readTree(runScript.run("{\"script\":\"-c\",\"args\":[\"echo hi\"]}"));
        assertFalse(inline.path("denied").asBoolean());
        assertTrue(inline.path("error").asText().contains("inline"));

        // 4) UseSkillTool：窗口截断尾注 + 拼错/缺参数自纠错
        Tool useSkill = findTool(tools, "use_skill");
        String firstChunk = useSkill.run("{\"name\":\"report\"}");
        assertTrue(firstChunk.contains("[skill: report, bytes 0..10 of 26]"));
        assertTrue(firstChunk.contains("offset=10"));

        String typo = useSkill.run("{\"name\":\"repot\"}");
        assertTrue(typo.contains("report"));

        String missing = useSkill.run("{}");
        assertTrue(missing.contains("missing required parameter"));
        assertTrue(missing.contains("report"));

        // 5) 套装 dispose 级联卸载全部子 fiber
        httpKit.dispose();
        shellKit.dispose();
        agentKit.dispose();
        root.scheduler.awaitIdle();
        assertNull(root.get("http"));
        assertNull(root.get("shell"));
        assertNull(root.get("agent"));
        assertNull(root.get("sessions"));
    }

    private static List<String> toolNames(ToolService tools) {
        List<String> names = new ArrayList<String>();
        for (Tool t : tools.snapshot()) {
            names.add(t.name());
        }
        return names;
    }

    private static Tool findTool(ToolService tools, String name) {
        for (Tool t : tools.snapshot()) {
            if (name.equals(t.name())) {
                return t;
            }
        }
        throw new AssertionError("tool not found: " + name);
    }

}
