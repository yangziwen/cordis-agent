package cordis.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import cordis.util.Maps;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@code cordis.core} 内核单测：依赖驱动挂载、级联卸载与恢复、effect 逆序回收、
 * 多租户隔离、Promise/Deferred 主循环语义与事件派发。
 */
public class CoreLifecycleTest {

    private Context root;

    @Before
    public void setUp() {
        root = Context.root();
    }

    @After
    public void tearDown() {
        if (root != null) {
            root.scheduler.shutdown();
        }
    }

    private static final class DummyService extends Service {
        final String label;

        DummyService(Context ctx, String name, String label) {
            super(ctx, name);
            this.label = label;
        }
    }

    @Test
    public void dependencyDrivenMountUnloadAndRecover() {
        final List<String> trace = Collections.synchronizedList(new ArrayList<String>());

        Component consumer = Component.requires(Component.named("consumer", (ctx, config) -> {
            DummyService db = ctx.get("db");
            trace.add("consumer:start:" + db.label);
            ctx.on("ping", args -> {
                trace.add("ping:" + args[0]);
                return null;
            });
            return () -> trace.add("consumer:stop:" + db.label);
        }), "db");

        Component provider = Component.named("provider", (ctx, config) -> {
            String label = String.valueOf(config.get("label"));
            new DummyService(ctx, "db", label);
            trace.add("provider:start:" + label);
            return () -> trace.add("provider:stop:" + label);
        });

        // 先装 consumer、再装 provider：顺序无关，provider 就绪后 consumer 自动 ACTIVE
        Fiber consumerFiber = root.registry.use(consumer, Maps.of());
        root.scheduler.awaitIdle();
        assertEquals(FiberState.PENDING, consumerFiber.state);

        Fiber dbFiber1 = root.registry.use(provider, Maps.of("label", "v1"));
        dbFiber1.await().join();
        root.scheduler.awaitIdle();
        assertEquals(FiberState.ACTIVE, consumerFiber.state);

        root.events.emit("ping", "hello");
        root.scheduler.awaitIdle();
        assertTrue(trace.contains("ping:hello"));

        // 卸载 provider：consumer 级联卸载回 PENDING（非 DISPOSED），监听器自动解绑
        dbFiber1.dispose();
        root.scheduler.awaitIdle();
        assertEquals(FiberState.DISPOSED, dbFiber1.state);
        assertEquals(FiberState.PENDING, consumerFiber.state);
        assertNull(root.get("db"));

        int beforeEmit = trace.size();
        root.events.emit("ping", "ignored");
        root.scheduler.awaitIdle();
        assertEquals(beforeEmit, trace.size());

        // 重装 provider：consumer 自动恢复为 ACTIVE
        Fiber dbFiber2 = root.registry.use(provider, Maps.of("label", "v2"));
        dbFiber2.await().join();
        root.scheduler.awaitIdle();
        assertEquals(FiberState.ACTIVE, consumerFiber.state);
        assertTrue(trace.contains("consumer:start:v2"));
    }

    @Test
    public void effectsDisposeInReverseOrder() {
        final List<String> order = Collections.synchronizedList(new ArrayList<String>());

        Component comp = Component.named("ordered", (ctx, config) -> {
            ctx.fiber().effect(() -> () -> order.add("first"), "first");
            ctx.fiber().effect(() -> () -> order.add("second"), "second");
            return () -> order.add("third");
        });

        Fiber fiber = root.registry.use(comp, Maps.of());
        fiber.await().join();
        fiber.dispose();
        root.scheduler.awaitIdle();

        assertEquals(Arrays.asList("third", "second", "first"), order);
    }

    @Test
    public void isolateSeparatesTenants() {
        Context tenantA = root.isolate("db");
        Context tenantB = root.isolate("db");

        Component dbComp = Component.named("db", (ctx, config) -> {
            new DummyService(ctx, "db", String.valueOf(config.get("label")));
            return () -> {
            };
        });

        Fiber fA = tenantA.registry.use(tenantA, dbComp, Maps.of("label", "A"));
        Fiber fB = tenantB.registry.use(tenantB, dbComp, Maps.of("label", "B"));
        fA.await().join();
        fB.await().join();

        assertEquals("A", ((DummyService) tenantA.get("db")).label);
        assertEquals("B", ((DummyService) tenantB.get("db")).label);
        assertNull(root.get("db"));

        // 卸载 A 不影响 B
        fA.dispose();
        root.scheduler.awaitIdle();
        assertNull(tenantA.get("db"));
        assertEquals("B", ((DummyService) tenantB.get("db")).label);
    }

    @Test
    public void promiseCombinatorsAndMainLoopJoinGuard() {
        Deferred<Integer> deferred = root.scheduler.defer();
        AtomicReference<Boolean> thenOnMainLoop = new AtomicReference<Boolean>(false);

        Promise<String> chain = deferred.promise()
                .then(n -> {
                    thenOnMainLoop.set(root.scheduler.inMainLoop());
                    return n * 2;
                })
                .thenAsync(n -> root.scheduler.offload(() -> "val=" + n));

        // 幂等 resolve：只有第一次生效
        deferred.resolve(21);
        deferred.resolve(99);
        assertEquals("val=42", chain.join());
        assertEquals(Boolean.TRUE, thenOnMainLoop.get());

        // catchError 恢复
        String recovered = root.scheduler.<String>offload(() -> {
            throw new IllegalStateException("boom");
        }).catchError(e -> "fallback:" + e.getMessage()).join();
        assertEquals("fallback:boom", recovered);

        // Promise.all
        List<Integer> all = Promise.all(root.scheduler, Arrays.asList(
                root.scheduler.offload(() -> 1),
                root.scheduler.offload(() -> 2),
                root.scheduler.offload(() -> 3))).join();
        assertEquals(Arrays.asList(1, 2, 3), all);

        // 在主循环上调用 join 必须 fail-fast 防止自死锁
        AtomicReference<Throwable> joinError = new AtomicReference<Throwable>();
        Deferred<String> pending = root.scheduler.defer();
        root.scheduler.execute(() -> {
            try {
                pending.promise().join();
            } catch (Throwable t) {
                joinError.set(t);
            }
        });
        root.scheduler.awaitIdle();
        assertTrue(joinError.get() instanceof IllegalStateException);
        assertTrue(joinError.get().getMessage().contains("main loop"));
    }

    @Test
    public void eventsSerialWaterfallAndAutoUnbind() {
        AtomicInteger secondCalled = new AtomicInteger();
        Disposable d1 = root.on("check", args -> "handled-by-1");
        root.on("check", args -> {
            secondCalled.incrementAndGet();
            return "handled-by-2";
        });

        assertEquals("handled-by-1", root.events.serial("check").join());
        assertEquals(0, secondCalled.get());

        // 解绑第一个后落到第二个
        d1.dispose();
        assertEquals("handled-by-2", root.events.bail("check").join());
        assertEquals(1, secondCalled.get());

        // waterfall 管道改写
        root.on("prompt", args -> args[0] + "+skills");
        root.on("prompt", args -> args[0] + "+safety");
        Object result = root.events.waterfall("prompt", "base").join();
        assertEquals("base+skills+safety", result);
    }

}
