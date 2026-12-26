package cordis.fs;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import cordis.core.Context;
import cordis.util.Maps;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@code cordis.fs} 单测：词法与符号链接沙箱、按行读取、二进制拒读、
 * 写前审批、精确替换 edit、删除约束与 grep。
 */
public class FileSystemServiceTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Context root;
    private Path workspace;
    private Path outside;

    @Before
    public void setUp() throws Exception {
        workspace = tmp.newFolder("ws").toPath();
        outside = tmp.newFile("secret.txt").toPath();
        Files.write(outside, "top-secret".getBytes(StandardCharsets.UTF_8));
        Files.write(workspace.resolve("notes.txt"),
                "line1\nline2 TODO\nline3\nline4 TODO\n".getBytes(StandardCharsets.UTF_8));
    }

    @After
    public void tearDown() {
        if (root != null) {
            root.scheduler.shutdown();
        }
    }

    private FileSystemService startFs(ApprovalGate gate) {
        root = Context.root();
        root.registry.use(FileSystemPlugin.INSTANCE,
                Maps.of("root", workspace.toString(), "approval", gate)).await().join();
        return root.get("filesystem");
    }

    @Test
    public void sandboxBlocksLexicalAndSymlinkEscape() throws Exception {
        FileSystemService fs = startFs(ApprovalGate.denyAll());

        // 相对穿越
        try {
            fs.readSync("../secret.txt", 1, 10);
            fail("expected escape rejection");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("escapes"));
        }

        // 绝对路径
        try {
            fs.readSync(outside.toAbsolutePath().toString(), 1, 10);
            fail("expected absolute path rejection");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("escapes"));
        }

        // 符号链接逃逸
        Path link = workspace.resolve("evil-link.txt");
        Files.createSymbolicLink(link, outside);
        try {
            fs.readSync("evil-link.txt", 1, 10);
            fail("expected symlink escape rejection");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("symlink") || e.getMessage().contains("escapes"));
        }
    }

    @Test
    public void readSliceAndRejectBinary() throws Exception {
        FileSystemService fs = startFs(ApprovalGate.denyAll());

        FileSlice slice = fs.readSync("notes.txt", 2, 2);
        assertEquals(2, slice.startLine);
        assertEquals(4, slice.totalLines);
        assertEquals(Arrays.asList("line2 TODO", "line3"), slice.lines);

        // 含 NUL 字节的二进制文件拒读
        Files.write(workspace.resolve("bin.dat"), new byte[]{0x50, 0x4b, 0x00, 0x03});
        try {
            fs.readSync("bin.dat", 1, 10);
            fail("expected binary file rejection");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().toLowerCase().contains("binary"));
        }
    }

    @Test
    public void defaultApprovalDeniesWriteAndDelete() {
        FileSystemService fs = startFs(ApprovalGate.denyAll());

        try {
            fs.writeSync("new.txt", "hello");
            fail("expected write denied");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("denied by approval gate"));
        }

        try {
            fs.deleteSync("notes.txt");
            fail("expected delete denied");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("denied by approval gate"));
        }
        assertTrue(Files.exists(workspace.resolve("notes.txt")));
    }

    @Test
    public void writeEditDeleteAndGrepWhenApproved() throws Exception {
        FileSystemService fs = startFs(request -> true);

        WriteResult created = fs.writeSync("doc.md", "alpha\nbeta\nalpha\n");
        assertTrue(created.created);

        // oldText 出现 2 次 → 拒绝模糊替换
        try {
            fs.editSync("doc.md", "alpha", "ALPHA");
            fail("expected ambiguous edit rejection");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("2 places"));
        }

        // 唯一匹配 → 成功替换
        fs.editSync("doc.md", "beta", "BETA");
        FileSlice after = fs.readSync("doc.md", 1, 10);
        assertEquals(Arrays.asList("alpha", "BETA", "alpha"), after.lines);

        // grep 按正则与 glob 过滤
        List<GrepHit> hits = fs.grepSync("TODO", "*.txt");
        assertEquals(2, hits.size());
        assertEquals(2, hits.get(0).line);
        assertEquals(4, hits.get(1).line);

        // 拒绝删非空目录与工作区根
        Files.createDirectories(workspace.resolve("sub"));
        Files.write(workspace.resolve("sub/a.txt"), "x".getBytes(StandardCharsets.UTF_8));
        try {
            fs.deleteSync("sub");
            fail("expected non-empty dir rejection");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("not empty") || e.getMessage().contains("空"));
        }
        try {
            fs.deleteSync(".");
            fail("expected workspace root delete rejection");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("root"));
        }

        // 删除普通文件成功
        fs.deleteSync("doc.md");
        assertFalse(Files.exists(workspace.resolve("doc.md")));
    }

}
