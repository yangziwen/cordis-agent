package cordis.agent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 上下文压缩器：将长会话的问答主干整理成「前 N 轮 + AI 摘要 + 最近 M 轮」。
 *
 * <h3>设计要点</h3>
 *
 * <ul>
 *   <li><b>非破坏性</b>：SQLite {@code messages} 表的原始记录一条不删，
 *       {@code /history} 回放与审计仍看完整历史；摘要单独落在
 *       {@code session_summaries} 表，记录 {@code (head_end_seq, covered_to_seq)} 区间。</li>
 *   <li><b>滚动增量</b>：以后轮次继续增长并再次命中阈值时，只把「旧摘要 + 新滑入中间段
 *       的几轮」送给模型更新摘要，不会把早已压缩过的历史反复重读，也不会每轮都调一次摘要。</li>
 *   <li><b>角色严格交替</b>：摘要以一组合成问答对注入历史（user 提供摘要、assistant 确认），
 *       保证发给任意 OpenAI 兼容网关的 {@code messages[]} 都满足严格的角色交替规则。</li>
 *   <li><b>失败安全降级</b>：摘要模型调用失败时只记日志、发事件，不阻塞正常对话——本轮退回
 *       未压缩的有效历史继续执行。</li>
 * </ul>
 */
final class ContextCompactor {

    private static final Logger LOG = LoggerFactory.getLogger(ContextCompactor.class);

    private static final String SUMMARY_SYSTEM =
            "你是一个精准的对话历史压缩助手。请把给定的对话记录压缩成简洁、结构化的中文摘要，"
                    + "供后续对话继续使用。\n"
                    + "要求：\n"
                    + "1. 必须保留：用户目标与约束、已达成的结论/决定、关键数据与代码/文件路径、尚未完成的待办事项；\n"
                    + "2. 去掉寒暄、重复表述与已经过时的试探；\n"
                    + "3. 使用条目列表输出，控制在 800 字以内，不要编造原文中没有的信息。";

    private static final String SUMMARY_USER_PREFIX =
            "【历史对话摘要】以下是更早的中间对话压缩后的关键信息，请结合这些信息继续后续对话：\n\n";

    private static final String SUMMARY_ASSISTANT_ACK =
            "好的，我已了解上述历史摘要，会结合这些关键信息继续后续对话。";

    private final MemoryService memory;

    private final LlmClient llm;

    private final CompactionPolicy policy;

    ContextCompactor(MemoryService memory, LlmClient llm, CompactionPolicy policy) {
        this.memory = memory;
        this.llm = llm;
        this.policy = policy == null ? CompactionPolicy.disabled() : policy;
    }

    CompactionPolicy policy() {
        return policy;
    }

    /**
     * 为即将开始的新一轮对话准备历史：加载问答主干、应用已有摘要、必要时触发滚动压缩。
     *
     * <p>返回的列表可变（{@link AgentService} 会向其追加本轮消息），但绝不修改
     * {@code messages} 表中的历史行。
     */
    Result prepare(String sessionId) {
        if (!policy.enabled()) {
            return new Result(memory.loadQaSync(sessionId), null, null);
        }

        List<MemoryService.QaEntry> entries = memory.loadQaEntriesSync(sessionId);
        if (entries.isEmpty()) {
            return new Result(new ArrayList<LlmMessage>(), null, null);
        }

        MemoryService.SessionSummary existing = memory.loadSummarySync(sessionId);
        Partition part = partition(entries, existing);
        List<LlmMessage> currentHistory = assemble(part.head, existing, part.tail);

        // 没有可滑入中间段的尾部轮次：无需（也无法）压缩
        int overflow = part.tail.size() - policy.keepTailTurns;
        if (overflow <= 0) {
            return new Result(currentHistory, null, null);
        }

        int effectiveTurns = part.head.size() + part.tail.size();
        int beforeChars = totalChars(currentHistory);
        if (!policy.shouldTrigger(effectiveTurns, beforeChars)) {
            return new Result(currentHistory, null, null);
        }

        List<Turn> toSummarize = part.tail.subList(0, overflow);
        List<Turn> remainingTail = part.tail.subList(overflow, part.tail.size());
        long headEndSeq = part.head.isEmpty() ? 0L : part.head.get(part.head.size() - 1).lastSeq();
        long newCoveredToSeq = toSummarize.get(toSummarize.size() - 1).lastSeq();

        try {
            String summary = summarize(existing == null ? null : existing.summary, toSummarize);
            if (summary == null || summary.trim().isEmpty()) {
                return new Result(currentHistory, null, null);
            }
            String trimmed = summary.trim();
            memory.saveSummarySync(sessionId, trimmed, headEndSeq, newCoveredToSeq);
            MemoryService.SessionSummary updated = new MemoryService.SessionSummary(
                    trimmed, headEndSeq, newCoveredToSeq, System.currentTimeMillis());
            List<LlmMessage> compactedHistory = assemble(part.head, updated, remainingTail);
            int afterChars = totalChars(compactedHistory);
            CompactionResult info = new CompactionResult(
                    toSummarize.size(), part.head.size(), remainingTail.size(),
                    beforeChars, afterChars, trimmed.length());
            LOG.info("compacted session={}: {} turns summarized, {} -> {} chars",
                    sessionId, info.summarizedTurns, info.beforeChars, info.afterChars);
            return new Result(compactedHistory, info, null);
        } catch (Exception e) {
            LOG.warn("context compaction failed for session={}, continuing without compaction",
                    sessionId, e);
            return new Result(currentHistory, null, e);
        }
    }

    // ---------- 内部：分轮与组装 ----------

    /**
     * 将问答主干划分为「头部保留轮次」与「尾部未压缩轮次」。
     *
     * <p>已有摘要时沿用其 {@code headEndSeq} 与 {@code coveredToSeq} 边界，
     * 避免中途调整配置把已压缩区间切乱；首次压缩时按 {@code keepHeadTurns} 切出头部。
     */
    private Partition partition(List<MemoryService.QaEntry> entries,
                                MemoryService.SessionSummary existing) {
        if (existing != null && existing.coveredToSeq >= existing.headEndSeq) {
            List<MemoryService.QaEntry> headEntries = new ArrayList<MemoryService.QaEntry>();
            List<MemoryService.QaEntry> tailEntries = new ArrayList<MemoryService.QaEntry>();
            for (MemoryService.QaEntry entry : entries) {
                if (entry.seq <= existing.headEndSeq) {
                    headEntries.add(entry);
                } else if (entry.seq > existing.coveredToSeq) {
                    tailEntries.add(entry);
                }
            }
            return new Partition(groupTurns(headEntries), groupTurns(tailEntries));
        }

        List<Turn> all = groupTurns(entries);
        int headCount = Math.min(policy.keepHeadTurns, all.size());
        return new Partition(
                new ArrayList<Turn>(all.subList(0, headCount)),
                new ArrayList<Turn>(all.subList(headCount, all.size())));
    }

    /**
     * 按轮分组：每条 {@code user} 消息开启新一轮，紧随其后的 {@code assistant} 归入同一轮，
     * 保证压缩边界永远落在完整轮次之间，不会拆散一问一答。
     */
    static List<Turn> groupTurns(List<MemoryService.QaEntry> entries) {
        List<Turn> turns = new ArrayList<Turn>();
        Turn current = null;
        for (MemoryService.QaEntry entry : entries) {
            if ("user".equals(entry.message.role) || current == null) {
                current = new Turn();
                turns.add(current);
            }
            current.entries.add(entry);
        }
        return turns;
    }

    private static List<LlmMessage> assemble(List<Turn> head,
                                             MemoryService.SessionSummary summary,
                                             List<Turn> tail) {
        List<LlmMessage> out = new ArrayList<LlmMessage>();
        appendTurns(out, head);
        if (summary != null && !summary.summary.isEmpty()) {
            out.add(LlmMessage.user(SUMMARY_USER_PREFIX + summary.summary));
            out.add(LlmMessage.assistant(LlmReply.answer(SUMMARY_ASSISTANT_ACK)));
        }
        appendTurns(out, tail);
        return out;
    }

    private static void appendTurns(List<LlmMessage> out, List<Turn> turns) {
        for (Turn turn : turns) {
            for (MemoryService.QaEntry entry : turn.entries) {
                out.add(entry.message);
            }
        }
    }

    private String summarize(String previousSummary, List<Turn> newTurns) throws Exception {
        StringBuilder prompt = new StringBuilder();
        if (previousSummary != null && !previousSummary.isEmpty()) {
            prompt.append("【已有历史摘要】\n")
                    .append(previousSummary)
                    .append("\n\n【新增需要合并进摘要的对话】\n");
        } else {
            prompt.append("【需要压缩摘要的对话】\n");
        }
        for (int i = 0; i < newTurns.size(); i++) {
            prompt.append("--- 第 ").append(i + 1).append(" 轮 ---\n");
            for (MemoryService.QaEntry entry : newTurns.get(i).entries) {
                String label = "user".equals(entry.message.role) ? "用户" : "助手";
                prompt.append(label).append("：").append(entry.message.content).append('\n');
            }
        }
        prompt.append("\n请输出更新后的精炼摘要（合并保留已有摘要中仍然有效的要点）：");

        // 不传工具、不传 onDelta：摘要是后台内部动作，不向用户流式输出
        List<LlmMessage> request = Collections.singletonList(LlmMessage.user(prompt.toString()));
        LlmReply reply = llm.chat(request, Collections.<Tool>emptyList(), SUMMARY_SYSTEM);
        return reply == null ? "" : reply.content;
    }

    private static int totalChars(List<LlmMessage> messages) {
        int chars = 0;
        for (LlmMessage message : messages) {
            if (message.content != null) {
                chars += message.content.length();
            }
        }
        return chars;
    }

    // ---------- 内部数据结构 ----------

    static final class Turn {

        final List<MemoryService.QaEntry> entries = new ArrayList<MemoryService.QaEntry>();

        long lastSeq() {
            return entries.get(entries.size() - 1).seq;
        }

    }

    private static final class Partition {

        final List<Turn> head;

        final List<Turn> tail;

        Partition(List<Turn> head, List<Turn> tail) {
            this.head = head;
            this.tail = tail;
        }

    }

    static final class Result {

        final List<LlmMessage> history;

        /** 本次实际触发压缩时非空；未触发或失败降级时为 null */
        final CompactionResult compacted;

        /** 压缩失败时的异常（已降级，不阻断对话），用于发诊断事件 */
        final Throwable error;

        Result(List<LlmMessage> history, CompactionResult compacted, Throwable error) {
            this.history = history;
            this.compacted = compacted;
            this.error = error;
        }

    }

}
