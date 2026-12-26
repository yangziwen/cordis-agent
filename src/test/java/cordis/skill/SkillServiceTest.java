package cordis.skill;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import cordis.core.Context;
import cordis.util.Maps;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@code cordis.skill} 单测：技能目录扫描、清单生成、字节窗口续读与未知技能自纠错提示。
 */
public class SkillServiceTest {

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
    public void scanManifestAndWindowedBodyRead() throws Exception {
        Path skillsRoot = tmp.newFolder("skills").toPath();

        // 1) 带 skill.json 的技能
        Path writer = skillsRoot.resolve("markdown-writer");
        Files.createDirectories(writer);
        Files.write(writer.resolve("skill.json"),
                "{\"description\":\"输出团队规范 Markdown\"}".getBytes(StandardCharsets.UTF_8));
        String body = "0123456789abcdefghijABCDEFGHIJ";
        Files.write(writer.resolve("SKILL.md"), body.getBytes(StandardCharsets.UTF_8));

        // 2) 无 skill.json → 退化读取 SKILL.md 首行
        Path fallback = skillsRoot.resolve("plain-skill");
        Files.createDirectories(fallback);
        Files.write(fallback.resolve("SKILL.md"),
                "# 极简技能说明\n正文内容\n".getBytes(StandardCharsets.UTF_8));

        // 3) 没有 SKILL.md 的目录应被忽略
        Files.createDirectories(skillsRoot.resolve("ignored-dir"));

        root = Context.root();
        root.registry.use(SkillPlugin.INSTANCE, Maps.of(
                "root", skillsRoot.toString(),
                "maxLoadBytes", 12)).await().join();
        SkillService service = root.get("skills");

        assertEquals(2, service.list().size());
        assertNotNull(service.find("markdown-writer"));
        assertNull(service.find("ignored-dir"));

        String section = service.systemSection();
        assertTrue(section.contains("markdown-writer: 输出团队规范 Markdown"));
        assertTrue(section.contains("plain-skill:"));

        // 窗口续读：12 + 12 + 6 = 30 字节
        SkillSlice p1 = service.bodySync("markdown-writer", 0);
        assertEquals("0123456789ab", p1.text);
        assertTrue(p1.truncated());

        SkillSlice p2 = service.bodySync("markdown-writer", p1.offset + p1.length);
        assertEquals("cdefghijABCD", p2.text);
        assertTrue(p2.truncated());

        SkillSlice p3 = service.bodySync("markdown-writer", p2.offset + p2.length);
        assertEquals("EFGHIJ", p3.text);
        assertFalse(p3.truncated());

        // 未知技能提示可用清单
        try {
            service.bodySync("no-such-skill", 0);
            fail("expected unknown skill exception");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("markdown-writer"));
        }
    }

}
