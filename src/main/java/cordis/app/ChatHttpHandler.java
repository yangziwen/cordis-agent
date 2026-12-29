package cordis.app;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cordis.agent.AgentCall;
import cordis.agent.AgentListener;
import cordis.agent.AgentResult;
import cordis.agent.CompactionResult;
import cordis.agent.HistoryStats;
import cordis.agent.LlmMessage;
import cordis.agent.SessionInfo;
import cordis.agent.SessionService;

/**
 * 对话与会话管理 HTTP/SSE 处理器（包内私有）：
 * 负责 {@code /chat}、{@code /stream}、{@code /reset}、{@code /stop}、
 * {@code /history}、{@code /sessions} 以及 SSE 事件拼装与断线续接。
 */
final class ChatHttpHandler {

    private static final Logger LOG = LoggerFactory.getLogger(AgentServer.class);

    /** 单条工具结果在事件里的截断长度 */
    private static final int EVENT_RESULT_MAX = 300;

    private final ServerConfig config;

    private final Supplier<SessionService> sessionsSupplier;

    private final RunStreamHub runHub;

    private final BooleanSupplier authReadySupplier;

    ChatHttpHandler(ServerConfig config, Supplier<SessionService> sessionsSupplier,
                    RunStreamHub runHub, BooleanSupplier authReadySupplier) {
        this.config = config;
        this.sessionsSupplier = sessionsSupplier;
        this.runHub = runHub;
        this.authReadySupplier = authReadySupplier;
    }

    void handleChat(HttpExchange exchange) {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            HttpCodec.writeError(exchange, 405, "use POST");
            return;
        }
        if (!authReadySupplier.getAsBoolean()) {
            HttpCodec.writeError(exchange, 401, "未配置 API Key，请先在网页控制台录入");
            return;
        }
        String session = "-";
        try {
            JsonNode request = HttpCodec.JSON.readTree(HttpCodec.readBody(exchange));
            String message = HttpCodec.text(request, "message");
            if (message.isEmpty()) {
                HttpCodec.writeError(exchange, 400, "missing \"message\"");
                return;
            }
            session = HttpCodec.text(request, "session");
            if (session.isEmpty()) {
                session = UUID.randomUUID().toString().substring(0, 8);
            }
            boolean stream = request.path("stream").asBoolean(false)
                    || HttpCodec.acceptsEventStream(exchange);
            if (stream) {
                chatStream(exchange, message, session);
            } else {
                chatOnce(exchange, message, session);
            }
        } catch (Exception e) {
            LOG.warn("chat failed, session={}", session, e);
            HttpCodec.writeError(exchange, 500, HttpCodec.messageOf(e));
        }
    }

    /** 断线续接端点：{@code GET /stream?session=<id>[&runId=<runId>]} */
    void handleStream(HttpExchange exchange) {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            HttpCodec.writeError(exchange, 405, "use GET");
            return;
        }
        try {
            String session = HttpCodec.queryParam(exchange, "session").trim();
            if (session.isEmpty()) {
                HttpCodec.writeError(exchange, 400, "missing \"session\"");
                return;
            }
            String runId = HttpCodec.queryParam(exchange, "runId").trim();
            RunStreamHub.Run run = runHub.find(session, runId);
            if (run == null) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            serveSse(exchange, run.subscribe());
        } catch (Exception e) {
            LOG.warn("stream attach failed", e);
            HttpCodec.writeError(exchange, 500, HttpCodec.messageOf(e));
        }
    }

    void handleReset(HttpExchange exchange) {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            HttpCodec.writeError(exchange, 405, "use POST");
            return;
        }
        try {
            JsonNode request = HttpCodec.JSON.readTree(HttpCodec.readBody(exchange));
            String session = HttpCodec.text(request, "session");
            boolean cleared = false;
            if (!session.isEmpty()) {
                cleared = sessions().resetSync(session);
                runHub.clearRecent(session);
            }
            ObjectNode body = HttpCodec.JSON.createObjectNode();
            body.put("session", session);
            body.put("cleared", cleared);
            HttpCodec.writeJson(exchange, 200, HttpCodec.JSON.writeValueAsBytes(body));
        } catch (Exception e) {
            LOG.warn("reset failed", e);
            HttpCodec.writeError(exchange, 500, HttpCodec.messageOf(e));
        }
    }

    /** 打断某个会话正在跑的那一轮（轮次边界生效） */
    void handleStop(HttpExchange exchange) {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            HttpCodec.writeError(exchange, 405, "use POST");
            return;
        }
        try {
            JsonNode request = HttpCodec.JSON.readTree(HttpCodec.readBody(exchange));
            String session = HttpCodec.text(request, "session");
            int stopped = session.isEmpty() ? 0 : sessions().cancel(session);
            ObjectNode body = HttpCodec.JSON.createObjectNode();
            body.put("session", session);
            body.put("stopping", stopped > 0);
            HttpCodec.writeJson(exchange, 200, HttpCodec.JSON.writeValueAsBytes(body));
        } catch (Exception e) {
            LOG.warn("stop failed", e);
            HttpCodec.writeError(exchange, 500, HttpCodec.messageOf(e));
        }
    }

    /** 回放会话的问答主干（qa=1）；有进行中轮次时返回基线历史及活跃轮次信息 */
    void handleHistory(HttpExchange exchange) {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            HttpCodec.writeError(exchange, 405, "use POST");
            return;
        }
        String session = "-";
        try {
            JsonNode request = HttpCodec.JSON.readTree(HttpCodec.readBody(exchange));
            session = HttpCodec.text(request, "session");
            RunStreamHub.Run active = session.isEmpty() ? null : runHub.current(session);
            List<LlmMessage> history;
            if (session.isEmpty()) {
                history = new ArrayList<LlmMessage>();
            } else if (active != null) {
                history = active.baseHistory();
            } else {
                history = sessions().historySync(session);
            }
            ObjectNode body = HttpCodec.JSON.createObjectNode();
            body.put("session", session);
            body.put("count", history.size());
            ArrayNode items = body.putArray("messages");
            for (LlmMessage message : history) {
                ObjectNode item = items.addObject();
                item.put("role", message.role);
                item.put("content", message.content);
            }
            body.put("running", active != null);
            if (active != null) {
                body.put("runId", active.runId());
                body.put("activeMessage", active.userMessage());
            }
            HttpCodec.writeJson(exchange, 200, HttpCodec.JSON.writeValueAsBytes(body));
        } catch (Exception e) {
            LOG.warn("history failed, session={}", session, e);
            HttpCodec.writeError(exchange, 500, HttpCodec.messageOf(e));
        }
    }

    /** 会话列表：含运行态标记；尚未落库的首轮新会话也会置顶返回 */
    void handleSessions(HttpExchange exchange) {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            HttpCodec.writeError(exchange, 405, "use GET");
            return;
        }
        try {
            List<SessionInfo> all = sessions().listSync();
            List<RunStreamHub.Run> activeRuns = runHub.activeSnapshot();
            Set<String> persistedIds = new HashSet<String>();
            for (SessionInfo info : all) {
                persistedIds.add(info.id);
            }
            Set<String> runningIds = new HashSet<String>();
            for (RunStreamHub.Run run : activeRuns) {
                runningIds.add(run.session());
            }
            ObjectNode body = HttpCodec.JSON.createObjectNode();
            ArrayNode items = body.putArray("sessions");
            Set<String> seen = new HashSet<String>();
            for (RunStreamHub.Run run : activeRuns) {
                if (!persistedIds.contains(run.session()) && seen.add(run.session())) {
                    ObjectNode item = items.addObject();
                    item.put("id", run.session());
                    item.put("title", sessionTitle(run.userMessage()));
                    item.put("createdAt", run.startedAt());
                    item.put("updatedAt", run.startedAt());
                    item.put("messages", 0);
                    item.put("running", true);
                }
            }
            for (SessionInfo info : all) {
                if (!seen.add(info.id)) {
                    continue;
                }
                ObjectNode item = items.addObject();
                item.put("id", info.id);
                item.put("title", info.title);
                item.put("createdAt", info.createdAt);
                item.put("updatedAt", info.updatedAt);
                item.put("messages", info.messageCount);
                item.put("running", runningIds.contains(info.id));
            }
            body.put("count", items.size());
            HttpCodec.writeJson(exchange, 200, HttpCodec.JSON.writeValueAsBytes(body));
        } catch (Exception e) {
            LOG.warn("sessions failed", e);
            HttpCodec.writeError(exchange, 500, HttpCodec.messageOf(e));
        }
    }

    // ---------- 两种响应 ----------

    /** 一次性 JSON：过程事件随响应一起返回，适合脚本与 curl */
    private void chatOnce(HttpExchange exchange, String message, String session)
            throws Exception {
        final List<Map<String, Object>> collected = new ArrayList<Map<String, Object>>();
        final long start = System.currentTimeMillis();
        AgentResult result = runSession(session, message, collector(collected));
        ObjectNode body = HttpCodec.JSON.createObjectNode();
        body.put("session", session);
        body.put("answer", result.answer == null ? "" : result.answer);
        body.put("stopReason", String.valueOf(result.stopReason));
        body.put("steps", result.steps);
        body.put("toolCalls", result.toolCalls);
        body.put("elapsedMs", System.currentTimeMillis() - start);
        ArrayNode events = body.putArray("events");
        for (Map<String, Object> event : collected) {
            events.add(HttpCodec.JSON.valueToTree(event));
        }
        if (config.debug()) {
            body.setAll((ObjectNode) HttpCodec.JSON.valueToTree(
                    statsSummary(statsEventsOf(collected))));
        }
        HttpCodec.writeJson(exchange, 200, HttpCodec.JSON.writeValueAsBytes(body));
    }

    /** SSE：先订阅再派发后台 worker，客户端断连不影响后台执行与后续重连 */
    private void chatStream(HttpExchange exchange, String message, String session)
            throws Exception {
        RunStreamHub.Run run = runHub.open(session, message, sessions().historySync(session));
        RunStreamHub.Subscription initial = run.subscribe();
        try {
            launchStreamingRun(run);
        } catch (RuntimeException e) {
            initial.cancel();
            throw e;
        }
        serveSse(exchange, initial);
    }

    private void launchStreamingRun(final RunStreamHub.Run run) {
        final String session = run.session();
        final String message = run.userMessage();
        final RunTally tally = new RunTally();
        final long start = System.currentTimeMillis();
        final List<Map<String, Object>> statsEvents =
                Collections.synchronizedList(new ArrayList<Map<String, Object>>());
        final AgentListener listener = new AgentListener() {
            @Override
            public void onStep(int step, int visibleTools) {
                if (step == 1) {
                    try {
                        run.setBaseHistory(sessions().historySync(session));
                    } catch (Exception ignored) {
                        // 校准失败沿用初始快照
                    }
                }
                run.publish(stepEvent(step, visibleTools));
            }

            @Override
            public void onToolStart(String name, String arguments) {
                Map<String, Object> event = event("tool_start");
                event.put("name", name);
                event.put("arguments", HttpCodec.brief(arguments, EVENT_RESULT_MAX));
                run.publish(event);
            }

            @Override
            public void onToolResult(String name, String result) {
                Map<String, Object> event = event("tool");
                event.put("name", name);
                event.put("result", HttpCodec.brief(result, EVENT_RESULT_MAX));
                run.publish(event);
            }

            @Override
            public void onDelta(String text) {
                run.publishDelta(text);
            }

            @Override
            public void onStats(int step, HistoryStats stats) {
                Map<String, Object> event = statsEvent(step, stats);
                statsEvents.add(event);
                run.publish(event);
            }

            @Override
            public void onCompacted(CompactionResult result) {
                try {
                    run.setBaseHistory(sessions().historySync(session));
                } catch (Exception ignored) {
                    // 校准失败不影响对话
                }
                run.publish(compactedEvent(result));
            }
        };
        final AgentListener counted = tallying(listener, tally);
        final AgentCall call;
        try {
            call = sessions().send(session, message, counted);
        } catch (RuntimeException e) {
            Map<String, Object> error = event("error");
            error.put("message", HttpCodec.messageOf(e));
            runHub.finish(run, error);
            throw e;
        }
        call.completion().handle((result, error) -> {
            if (error == null) {
                runHub.finish(run, buildFinalEvent(session, result, start, statsEvents));
            } else if (error instanceof CancellationException) {
                call.finished().handle((ignored, finishErr) -> {
                    AgentResult cancelled = new AgentResult("", AgentResult.StopReason.CANCELLED,
                            tally.steps, tally.toolCalls);
                    runHub.finish(run, buildFinalEvent(session, cancelled, start, statsEvents));
                });
            } else {
                LOG.warn("chat stream failed, session={}", session, error);
                final Map<String, Object> err = event("error");
                err.put("message", HttpCodec.messageOf(error));
                call.finished().handle((ignored, finishErr) -> runHub.finish(run, err));
            }
        });
    }

    private AgentResult runSession(String session, String message, AgentListener listener)
            throws Exception {
        final RunTally tally = new RunTally();
        final AgentListener counted =
                tallying(listener == null ? AgentListener.NONE : listener, tally);
        final AgentCall call = sessions().send(session, message, counted);
        try {
            return call.completion().join();
        } catch (CancellationException e) {
            call.finished().join();
            return new AgentResult("", AgentResult.StopReason.CANCELLED,
                    tally.steps, tally.toolCalls);
        }
    }

    private SessionService sessions() {
        return sessionsSupplier.get();
    }

    private Map<String, Object> buildFinalEvent(String session, AgentResult result,
                                                long start, List<Map<String, Object>> statsEvents) {
        Map<String, Object> finalEvent = event("final");
        finalEvent.put("session", session);
        finalEvent.put("answer", result.answer == null ? "" : result.answer);
        finalEvent.put("stopReason", String.valueOf(result.stopReason));
        finalEvent.put("steps", result.steps);
        finalEvent.put("toolCalls", result.toolCalls);
        finalEvent.put("elapsedMs", System.currentTimeMillis() - start);
        if (config.debug()) {
            List<Map<String, Object>> copy;
            synchronized (statsEvents) {
                copy = new ArrayList<Map<String, Object>>(statsEvents);
            }
            finalEvent.putAll(statsSummary(copy));
        }
        return finalEvent;
    }

    private static void serveSse(HttpExchange exchange, RunStreamHub.Subscription subscription)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream out = exchange.getResponseBody()) {
            subscription.writeTo(out);
        } catch (IOException ignored) {
            // 客户端主动断开（如刷新页面），后台 run 继续执行不受影响
        } finally {
            subscription.cancel();
            exchange.close();
        }
    }

    private static AgentListener collector(final List<Map<String, Object>> sink) {
        return new AgentListener() {
            @Override
            public void onStep(int step, int visibleTools) {
                sink.add(stepEvent(step, visibleTools));
            }

            @Override
            public void onToolResult(String name, String result) {
                Map<String, Object> event = event("tool");
                event.put("name", name);
                event.put("result", HttpCodec.brief(result, EVENT_RESULT_MAX));
                sink.add(event);
            }

            @Override
            public void onStats(int step, HistoryStats stats) {
                sink.add(statsEvent(step, stats));
            }

            @Override
            public void onCompacted(CompactionResult result) {
                sink.add(compactedEvent(result));
            }
        };
    }

    private static Map<String, Object> compactedEvent(CompactionResult result) {
        Map<String, Object> event = event("compacted");
        event.put("summarizedTurns", result.summarizedTurns);
        event.put("keptHead", result.keptHeadTurns);
        event.put("keptTail", result.keptTailTurns);
        event.put("beforeChars", result.beforeChars);
        event.put("afterChars", result.afterChars);
        event.put("summaryChars", result.summaryChars);
        return event;
    }

    private static Map<String, Object> statsEvent(int step, HistoryStats stats) {
        Map<String, Object> event = event("stats");
        event.put("step", step);
        event.put("systemChars", stats.systemChars);
        event.put("historyChars", stats.totalChars);
        event.put("userChars", stats.userChars);
        event.put("assistantChars", stats.assistantChars);
        event.put("toolChars", stats.toolChars);
        event.put("messages", stats.messages);
        return event;
    }

    private static List<Map<String, Object>> statsEventsOf(List<Map<String, Object>> events) {
        List<Map<String, Object>> statsEvents = new ArrayList<Map<String, Object>>();
        for (Map<String, Object> event : events) {
            if ("stats".equals(event.get("type"))) {
                statsEvents.add(event);
            }
        }
        return statsEvents;
    }

    private static Map<String, Object> statsSummary(List<Map<String, Object>> statsEvents) {
        Map<String, Object> summary = new LinkedHashMap<String, Object>();
        if (statsEvents.isEmpty()) {
            return summary;
        }
        List<Integer> byStep = new ArrayList<Integer>();
        int lastRequest = 0;
        for (Map<String, Object> stats : statsEvents) {
            int historyChars = (Integer) stats.get("historyChars");
            int systemChars = (Integer) stats.get("systemChars");
            byStep.add(historyChars);
            lastRequest = historyChars + systemChars;
        }
        summary.put("requestCharsByStep", byStep);
        summary.put("finalRequestChars", lastRequest);
        return summary;
    }

    private static Map<String, Object> stepEvent(int step, int visibleTools) {
        Map<String, Object> event = event("step");
        event.put("index", step);
        event.put("tools", visibleTools);
        return event;
    }

    private static Map<String, Object> event(String type) {
        Map<String, Object> event = new LinkedHashMap<String, Object>();
        event.put("type", type);
        return event;
    }

    private static String sessionTitle(String content) {
        if (content == null) {
            return "";
        }
        String flat = content.replaceAll("\\s+", " ").trim();
        return flat.length() > 40 ? flat.substring(0, 40) + "…" : flat;
    }

    private static final class RunTally {

        volatile int steps;

        volatile int toolCalls;

    }

    private static AgentListener tallying(final AgentListener delegate, final RunTally tally) {
        return new AgentListener() {
            @Override
            public void onStep(int step, int visibleTools) {
                tally.steps++;
                delegate.onStep(step, visibleTools);
            }

            @Override
            public void onToolStart(String name, String arguments) {
                delegate.onToolStart(name, arguments);
            }

            @Override
            public void onToolResult(String name, String result) {
                tally.toolCalls++;
                delegate.onToolResult(name, result);
            }

            @Override
            public void onDelta(String text) {
                delegate.onDelta(text);
            }

            @Override
            public void onReply(String content) {
                delegate.onReply(content);
            }

            @Override
            public void onStats(int step, HistoryStats stats) {
                delegate.onStats(step, stats);
            }

            @Override
            public void onCompacted(CompactionResult result) {
                delegate.onCompacted(result);
            }
        };
    }

}
