package cordis.http;

import java.net.URI;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * {@code cordis.http} 核心纯逻辑单测：{@link HttpAccessPolicy} 主机/端口/协议白名单
 * 与 {@link SseParser} 增量状态机。
 */
public class HttpCoreTest {

    @Test
    public void accessPolicyExactWildcardPortAndScheme() {
        HttpAccessPolicy deny = HttpAccessPolicy.denyAll();
        assertFalse(deny.open());
        assertFalse(deny.allow(URI.create("https://example.com")));

        HttpAccessPolicy policy = HttpAccessPolicy.hosts(
                "api.example.com", "*.corp.com", "local.test:8080");
        assertFalse(policy.open());
        assertTrue(policy.allow(URI.create("https://api.example.com/v1")));
        assertTrue(policy.allow(URI.create("http://API.EXAMPLE.COM:9000/v1")));
        assertTrue(policy.allow(URI.create("https://a.b.corp.com/x")));
        assertFalse(policy.allow(URI.create("https://corp.com/x")));        // *.corp.com 不含裸域
        assertTrue(policy.allow(URI.create("http://local.test:8080/ok")));
        assertFalse(policy.allow(URI.create("http://local.test:8081/no")));
        assertFalse(policy.allow(URI.create("file:///etc/passwd")));
        assertFalse(policy.allow(URI.create("ftp://api.example.com/a")));

        HttpAccessPolicy wildcard = HttpAccessPolicy.hosts("*");
        assertTrue(wildcard.open());
        assertTrue(wildcard.allow(URI.create("https://anything.example.org")));
        assertFalse(wildcard.allow(URI.create("file:///etc/passwd")));
    }

    @Test
    public void sseParserHandlesMultilineCommentsAndFlush() {
        SseParser parser = new SseParser();

        // 注释行与空事件块忽略
        assertNull(parser.accept(": keep-alive"));
        assertNull(parser.accept("event: ping"));
        assertNull(parser.accept(""));

        // 完整多行 data 块
        assertNull(parser.accept("id: 7"));
        assertNull(parser.accept("event: delta"));
        assertNull(parser.accept("data: line1"));
        assertNull(parser.accept("data: line2"));
        SseEvent first = parser.accept("");
        assertNotNull(first);
        assertEquals("7", first.id);
        assertEquals("delta", first.event);
        assertEquals("line1\nline2", first.data);

        // id 按规范延续、event 重置；无尾空行时通过 flush 吐出
        assertNull(parser.accept("data: [DONE]"));
        SseEvent tail = parser.flush();
        assertNotNull(tail);
        assertEquals("7", tail.id);
        assertNull(tail.event);
        assertEquals("[DONE]", tail.data);
        assertNull(parser.flush());
    }

}
