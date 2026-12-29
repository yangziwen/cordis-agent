package cordis.shell;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.After;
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
 * {@code cordis.shell} 单测：白名单策略、工作区脚本沙箱、禁内联代码、
 * 环境变量清洗、超时控制与 {@link ApprovalBoard} 异步人审生命周期。
 */
public class ShellPolicyAndServiceTest {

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
    public void commandPolicyAllowlistAndDenyAll() {
        assertFalse(CommandPolicy.denyAll().allow(ExecRequest.of("sh", "a.sh")));
        assertFalse(CommandPolicy.allowlist().allow(ExecRequest.of("sh", "a.sh")));

        CommandPolicy policy = CommandPolicy.allowlist("/usr/bin/python3", "sh");
        assertTrue(policy.allow(ExecRequest.of("python3", "run.py")));
        assertTrue(policy.allow(ExecRequest.of("/opt/bin/python3", "run.py")));
        assertTrue(policy.allow(ExecRequest.of("sh", "run.sh")));
        assertFalse(policy.allow(ExecRequest.of("curl", "https://example.com")));
    }

    @Test
    public void shellServiceSandboxInlineBlockAndTimeout() throws Exception {
        Path ws = tmp.newFolder("shell-ws").toPath();
        Files.write(ws.resolve("ok.sh"),
                "echo hello:$1\necho apikey=$CORDIS_JAVA_API_KEY\n".getBytes(StandardCharsets.UTF_8));
        Files.write(ws.resolve("slow.sh"),
                "sleep 5\n".getBytes(StandardCharsets.UTF_8));

        root = Context.root();
        root.registry.use(ShellPlugin.INSTANCE, Maps.of(
                "root", ws.toString(),
                "policy", CommandPolicy.allowlist("sh"),
                "timeoutMs", 5000L)).await().join();
        ShellService shell = root.get("shell");

        // 1) 正常执行工作区内脚本；元字符作为普通参数不经 shell 解释
        ExecResult ok = shell.runSync(ExecRequest.of("sh", "ok.sh", "a;echo injected"));
        assertTrue(ok.succeeded());
        assertTrue(ok.stdout.contains("hello:a;echo injected"));
        assertFalse(ok.stdout.contains("\ninjected"));
        // 敏感环境变量未透传
        assertTrue(ok.stdout.contains("apikey=\n"));

        // 2) 白名单外程序被拒
        try {
            shell.runSync(ExecRequest.of("python3", "ok.sh"));
            fail("expected policy denial");
        } catch (ExecDeniedException e) {
            assertTrue(e.getMessage().contains("denied"));
        }

        // 3) 禁止内联代码 -c
        try {
            shell.runSync(ExecRequest.of("sh", "-c", "echo hi"));
            fail("expected inline code rejection");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("inline"));
        }

        // 4) 脚本逃逸工作区被拒
        try {
            shell.runSync(ExecRequest.of("sh", "../outside.sh"));
            fail("expected script escape rejection");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("escape") || e.getMessage().contains("workspace"));
        }

        // 5) 超时被杀
        ExecResult timedOut = shell.runSync(ExecRequest.of("sh", "slow.sh").timeoutMs(250));
        assertTrue(timedOut.timedOut);
        assertFalse(timedOut.succeeded());
    }

    @Test
    public void approvalBoardAllowDenyTimeoutAndClose() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            ApprovalBoard board = new ApprovalBoard(3000L);
            ExecRequest req = ExecRequest.of("sh", "deploy.sh");

            // 允许
            Future<Boolean> f1 = pool.submit((Callable<Boolean>) () -> board.approve(req));
            ApprovalBoard.Pending p1 = waitPending(board);
            assertTrue(board.decide(p1.id, true));
            assertEquals(Boolean.TRUE, f1.get(3, TimeUnit.SECONDS));

            // 拒绝
            Future<Boolean> f2 = pool.submit((Callable<Boolean>) () -> board.approve(req));
            ApprovalBoard.Pending p2 = waitPending(board);
            assertTrue(board.decide(p2.id, false));
            assertEquals(Boolean.FALSE, f2.get(3, TimeUnit.SECONDS));

            // close 立刻唤醒挂起请求并抛 ExecDeniedException
            Future<Boolean> f3 = pool.submit((Callable<Boolean>) () -> board.approve(req));
            waitPending(board);
            board.close();
            try {
                f3.get(3, TimeUnit.SECONDS);
                fail("expected ExecDeniedException on close");
            } catch (Exception e) {
                assertTrue(e.getCause() instanceof ExecDeniedException);
            }

            // 超时自动拒绝
            ApprovalBoard shortBoard = new ApprovalBoard(150L);
            try {
                shortBoard.approve(req);
                fail("expected timeout denial");
            } catch (ExecDeniedException e) {
                assertTrue(e.getMessage().contains("timed out"));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static ApprovalBoard.Pending waitPending(ApprovalBoard board) throws Exception {
        long deadline = System.currentTimeMillis() + 2000L;
        while (System.currentTimeMillis() < deadline) {
            if (!board.pending().isEmpty()) {
                return board.pending().get(0);
            }
            Thread.sleep(20);
        }
        throw new AssertionError("no pending approval arrived");
    }

}
