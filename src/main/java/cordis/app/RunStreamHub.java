package cordis.app;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;

import cordis.agent.LlmMessage;

/**
 * 将「一轮 agent 执行」与「单条 HTTP SSE 连接」解耦的运行态事件中心。
 *
 * <p>浏览器发起 {@code POST /chat} 后若刷新页面或切换会话，原 HTTP 连接会立刻断开，
 * 但后台 worker 仍在跑完整轮并在结束时落库。通过本类：
 *
 * <ul>
 *   <li>每轮流式执行对应一个 {@link Run}，在内存里缓冲本轮已产生的 SSE 事件
 *       （连续的 {@code delta} 分片在重放缓冲区内自动合并，避免长回复占用大量小对象）；</li>
 *   <li>多个订阅方（原 {@code POST /chat} 连接、刷新后重连的 {@code GET /stream}、
 *       或同一会话的第二个标签页）可同时挂接，在单把锁内完成「快照已有缓冲 + 注册实时订阅」，
 *       不漏帧、不重帧；</li>
 *   <li>任一订阅方写 socket 抛 {@link IOException} 即立刻摘除并释放其 HTTP 线程，
 *       不影响后台执行与其他订阅方；</li>
 *   <li>结束后的 {@link Run} 会短暂保留在 {@code recentById}（默认 60 秒 / 最多 32 条），
 *       抹平「客户端刚从 {@code /history} 拿到 {@code running:true}，还没连上 {@code /stream}
 *       时本轮恰好结束」的竞态窗口。</li>
 * </ul>
 */
final class RunStreamHub {

    private static final int MAX_RECENT = 32;

    private static final long RECENT_TTL_MS = 60_000L;

    /** SSE 心跳间隔：长工具调用期间保活，并及时探测已静默断开的客户端 */
    static final long DEFAULT_HEARTBEAT_MS = 15_000L;

    private static final byte[] HEARTBEAT = ": ping\n\n".getBytes(StandardCharsets.UTF_8);

    private static final byte[] EOF = new byte[0];

    private final ObjectMapper json;

    private final long heartbeatMs;

    /** session → 进行中的轮次列表（FIFO；同会话串行，队头即当前执行中的轮次） */
    private final Map<String, List<Run>> activeBySession = new LinkedHashMap<String, List<Run>>();

    /** runId → 最近刚结束的轮次（供竞态窗口内 /stream 补发终态） */
    private final LinkedHashMap<String, Run> recentById = new LinkedHashMap<String, Run>();

    RunStreamHub(ObjectMapper json) {
        this(json, DEFAULT_HEARTBEAT_MS);
    }

    RunStreamHub(ObjectMapper json, long heartbeatMs) {
        this.json = json;
        this.heartbeatMs = Math.max(50L, heartbeatMs);
    }

    /** 登记一个新启动的流式轮次 */
    synchronized Run open(String session, String userMessage, List<LlmMessage> baseHistory) {
        String runId = UUID.randomUUID().toString().substring(0, 8);
        Run run = new Run(runId, session, userMessage, baseHistory, json, heartbeatMs);
        List<Run> list = activeBySession.get(session);
        if (list == null) {
            list = new ArrayList<Run>();
            activeBySession.put(session, list);
        }
        list.add(run);
        return run;
    }

    /** 发送终态事件（final 或 error）、从活跃表移出并转入短期保留区 */
    void finish(Run run, Map<String, Object> terminalPayload) {
        if (run == null) {
            return;
        }
        run.finish(terminalPayload);
        long now = System.currentTimeMillis();
        synchronized (this) {
            List<Run> list = activeBySession.get(run.session());
            if (list != null) {
                list.remove(run);
                if (list.isEmpty()) {
                    activeBySession.remove(run.session());
                }
            }
            recentById.put(run.runId(), run);
            pruneRecent(now);
        }
    }

    /** 返回该会话当前正在执行的轮次（队头）；无则返回 null */
    synchronized Run current(String session) {
        List<Run> list = activeBySession.get(session);
        return (list == null || list.isEmpty()) ? null : list.get(0);
    }

    /** 按 session + 可选 runId 查找可续接的轮次（先查活跃，再查近期已结束） */
    synchronized Run find(String session, String runId) {
        if (session == null || session.isEmpty()) {
            return null;
        }
        if (runId != null && !runId.isEmpty()) {
            List<Run> list = activeBySession.get(session);
            if (list != null) {
                for (Run run : list) {
                    if (runId.equals(run.runId())) {
                        return run;
                    }
                }
            }
            pruneRecent(System.currentTimeMillis());
            Run recent = recentById.get(runId);
            if (recent != null && session.equals(recent.session())) {
                return recent;
            }
            return null;
        }
        return current(session);
    }

    /** 当前有活跃轮次的会话快照（每个会话取队头），供 /sessions 展示运行态 */
    synchronized List<Run> activeSnapshot() {
        List<Run> snapshot = new ArrayList<Run>(activeBySession.size());
        for (List<Run> list : activeBySession.values()) {
            if (!list.isEmpty()) {
                snapshot.add(list.get(0));
            }
        }
        return snapshot;
    }

    /** 会话被 /reset 清空后移除该会话的近期缓存，避免重放已清空前的轮次 */
    synchronized void clearRecent(String session) {
        if (session == null || session.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<String, Run>> it = recentById.entrySet().iterator();
        while (it.hasNext()) {
            if (session.equals(it.next().getValue().session())) {
                it.remove();
            }
        }
    }

    /** 关服时唤醒并断开全部正在等待的 SSE 订阅方 */
    void closeAll() {
        List<Run> all = new ArrayList<Run>();
        synchronized (this) {
            for (List<Run> list : activeBySession.values()) {
                all.addAll(list);
            }
            activeBySession.clear();
            recentById.clear();
        }
        for (Run run : all) {
            run.closeAbruptly();
        }
    }

    private void pruneRecent(long now) {
        Iterator<Map.Entry<String, Run>> it = recentById.entrySet().iterator();
        while (it.hasNext()) {
            Run run = it.next().getValue();
            if (now - run.finishedAt() > RECENT_TTL_MS || recentById.size() > MAX_RECENT) {
                it.remove();
            } else {
                break;
            }
        }
    }

    /**
     * 单个进行中（或刚结束）的对话轮次。
     */
    static final class Run {

        private final String runId;

        private final String session;

        private final String userMessage;

        private final long startedAt;

        private final ObjectMapper json;

        private final long heartbeatMs;

        private volatile List<LlmMessage> baseHistory;

        private final Object lock = new Object();

        private final List<Entry> entries = new ArrayList<Entry>();

        private final List<LinkedBlockingQueue<byte[]>> subscribers =
                new ArrayList<LinkedBlockingQueue<byte[]>>();

        private boolean finished;

        private volatile long finishedAt;

        Run(String runId, String session, String userMessage,
            List<LlmMessage> baseHistory, ObjectMapper json, long heartbeatMs) {
            this.runId = runId;
            this.session = session;
            this.userMessage = userMessage == null ? "" : userMessage;
            this.startedAt = System.currentTimeMillis();
            this.baseHistory = copyHistory(baseHistory);
            this.json = json;
            this.heartbeatMs = heartbeatMs;
        }

        String runId() {
            return runId;
        }

        String session() {
            return session;
        }

        String userMessage() {
            return userMessage;
        }

        long startedAt() {
            return startedAt;
        }

        long finishedAt() {
            return finishedAt;
        }

        List<LlmMessage> baseHistory() {
            return baseHistory;
        }

        void setBaseHistory(List<LlmMessage> history) {
            this.baseHistory = copyHistory(history);
        }

        /** 发布一条普通过程事件（step / tool_start / tool / stats / compacted） */
        void publish(Map<String, Object> payload) {
            byte[] frame = encodeFrame(payload);
            if (frame == null) {
                return;
            }
            synchronized (lock) {
                if (finished) {
                    return;
                }
                entries.add(Entry.fixed(frame));
                broadcastLocked(frame);
            }
        }

        /** 发布一条流式文本分片：实时订阅方立即收到原文，重放缓冲合并连续分片 */
        void publishDelta(String text) {
            if (text == null || text.isEmpty()) {
                return;
            }
            byte[] frame = encodeDelta(text);
            if (frame == null) {
                return;
            }
            synchronized (lock) {
                if (finished) {
                    return;
                }
                Entry last = entries.isEmpty() ? null : entries.get(entries.size() - 1);
                if (last != null && last.isDelta()) {
                    last.delta.append(text);
                } else {
                    entries.add(Entry.delta(text));
                }
                broadcastLocked(frame);
            }
        }

        /** 发布终态事件（final 或 error）并关闭全部订阅流 */
        void finish(Map<String, Object> terminalPayload) {
            byte[] frame = encodeFrame(terminalPayload);
            synchronized (lock) {
                if (finished) {
                    return;
                }
                finished = true;
                finishedAt = System.currentTimeMillis();
                if (frame != null) {
                    entries.add(Entry.fixed(frame));
                    broadcastLocked(frame);
                }
                for (LinkedBlockingQueue<byte[]> queue : subscribers) {
                    queue.offer(EOF);
                }
                subscribers.clear();
            }
        }

        /** 服务关闭时的快速收尾：不发假 final，直接唤醒所有阻塞中的订阅方 */
        void closeAbruptly() {
            synchronized (lock) {
                if (finished) {
                    return;
                }
                finished = true;
                finishedAt = System.currentTimeMillis();
                for (LinkedBlockingQueue<byte[]> queue : subscribers) {
                    queue.offer(EOF);
                }
                subscribers.clear();
            }
        }

        /**
         * 原子完成「快照已缓冲事件 + 注册实时订阅」。
         *
         * <p>{@code POST /chat} 在启动后台 worker 之前先调用本方法，可保证首条连接
         * 逐片收到每一条实时 {@code delta}，不会因快响应抢跑而被重放缓冲合并；
         * {@code GET /stream} 重连时同样复用本方法，天然无漏帧、无重帧。
         */
        Subscription subscribe() {
            synchronized (lock) {
                List<byte[]> replay = snapshotLocked();
                boolean alreadyFinished = finished;
                LinkedBlockingQueue<byte[]> queue = null;
                if (!alreadyFinished) {
                    queue = new LinkedBlockingQueue<byte[]>();
                    subscribers.add(queue);
                }
                return new Subscription(this, replay, queue);
            }
        }

        /**
         * 将本轮事件（先重放已缓冲部分，再实时续传）写入 SSE 输出流。
         * 客户端断开时抛出 {@link IOException} 并自动退订；正常结束时返回。
         */
        void streamTo(OutputStream out) throws IOException {
            subscribe().writeTo(out);
        }

        private void unsubscribe(LinkedBlockingQueue<byte[]> queue) {
            if (queue == null) {
                return;
            }
            synchronized (lock) {
                subscribers.remove(queue);
            }
        }

        int subscriberCount() {
            synchronized (lock) {
                return subscribers.size();
            }
        }

        private void broadcastLocked(byte[] frame) {
            for (LinkedBlockingQueue<byte[]> queue : subscribers) {
                queue.offer(frame);
            }
        }

        private List<byte[]> snapshotLocked() {
            List<byte[]> out = new ArrayList<byte[]>(entries.size());
            for (Entry entry : entries) {
                if (entry.isDelta()) {
                    byte[] frame = encodeDelta(entry.delta.toString());
                    if (frame != null) {
                        out.add(frame);
                    }
                } else {
                    out.add(entry.fixed);
                }
            }
            return out;
        }

        private byte[] encodeDelta(String text) {
            Map<String, Object> payload = new LinkedHashMap<String, Object>();
            payload.put("type", "delta");
            payload.put("text", text);
            return encodeFrame(payload);
        }

        private byte[] encodeFrame(Map<String, Object> payload) {
            try {
                return ("data: " + json.writeValueAsString(payload) + "\n\n")
                        .getBytes(StandardCharsets.UTF_8);
            } catch (Exception e) {
                return null;
            }
        }

        private static List<LlmMessage> copyHistory(List<LlmMessage> history) {
            if (history == null || history.isEmpty()) {
                return Collections.emptyList();
            }
            return Collections.unmodifiableList(new ArrayList<LlmMessage>(history));
        }

        private static final class Entry {

            final byte[] fixed;

            final StringBuilder delta;

            private Entry(byte[] fixed, StringBuilder delta) {
                this.fixed = fixed;
                this.delta = delta;
            }

            static Entry fixed(byte[] frame) {
                return new Entry(frame, null);
            }

            static Entry delta(String text) {
                return new Entry(null, new StringBuilder(text));
            }

            boolean isDelta() {
                return delta != null;
            }

        }

    }

    /**
     * 单次 SSE 连接的订阅句柄：承载「已缓冲快照 + 实时队列」，支持在异常路径主动退订。
     */
    static final class Subscription {

        private final Run run;

        private final List<byte[]> replay;

        private final LinkedBlockingQueue<byte[]> queue;

        Subscription(Run run, List<byte[]> replay, LinkedBlockingQueue<byte[]> queue) {
            this.run = run;
            this.replay = replay;
            this.queue = queue;
        }

        void writeTo(OutputStream out) throws IOException {
            try {
                for (byte[] frame : replay) {
                    out.write(frame);
                }
                out.flush();
                if (queue == null) {
                    return;
                }
                while (true) {
                    byte[] frame;
                    try {
                        frame = queue.poll(run.heartbeatMs, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (frame == null) {
                        out.write(HEARTBEAT);
                        out.flush();
                        continue;
                    }
                    if (frame == EOF) {
                        return;
                    }
                    out.write(frame);
                    out.flush();
                }
            } finally {
                cancel();
            }
        }

        void cancel() {
            run.unsubscribe(queue);
        }

    }

}
