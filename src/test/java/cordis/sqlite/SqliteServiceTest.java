package cordis.sqlite;

import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Test;

import cordis.core.Context;
import cordis.util.Maps;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/**
 * {@code cordis.sqlite} 单测：两段式异步初始化、参数化查询、事务提交与异常回滚。
 */
public class SqliteServiceTest {

    private Context root;

    @After
    public void tearDown() {
        if (root != null) {
            root.scheduler.shutdown();
        }
    }

    @Test
    public void executeQueryAndTransactionRollback() {
        root = Context.root();
        root.registry.use(SqlitePlugin.INSTANCE,
                Maps.of("url", "jdbc:sqlite::memory:")).await().join();
        SqliteService db = root.get("sqlite");

        db.execute("CREATE TABLE items (id INTEGER PRIMARY KEY, name TEXT NOT NULL)");
        db.transaction(() -> {
            db.execute("INSERT INTO items (id, name) VALUES (?, ?)", 1, "alpha");
            db.execute("INSERT INTO items (id, name) VALUES (?, ?)", 2, "beta");
        });

        List<Map<String, Object>> rows = db.query("SELECT id, name FROM items ORDER BY id");
        assertEquals(2, rows.size());
        assertEquals("alpha", rows.get(0).get("name"));
        assertEquals("beta", rows.get(1).get("name"));

        // 事务中抛异常应完整回滚
        try {
            db.transaction(() -> {
                db.execute("INSERT INTO items (id, name) VALUES (?, ?)", 3, "gamma");
                throw new IllegalStateException("abort");
            });
            fail("expected rollback exception");
        } catch (IllegalStateException e) {
            assertEquals("abort", e.getMessage());
        }

        List<Map<String, Object>> after = db.query("SELECT id FROM items");
        assertEquals(2, after.size());
    }

}
