package cordis.agent;

/**
 * 上下文压缩策略（头尾保留 + 中间摘要）。
 *
 * <p>模型上下文随轮次线性增长；本策略把较长的问答历史整理成三段：
 *
 * <pre>
 *   [前 keepHeadTurns 轮原文]  +  [中间轮次的 AI 摘要]  +  [最近 keepTailTurns 轮原文]
 * </pre>
 *
 * <h3>触发条件</h3>
 *
 * <p>仅当同时满足以下两条时触发压缩：
 * <ol>
 *   <li><b>存在可压缩的中间段</b>：当前有效历史中，尾部未压缩轮数大于 {@code keepTailTurns}
 *       （首次压缩即总轮数 &gt; {@code keepHeadTurns + keepTailTurns}）；</li>
 *   <li><b>命中任一阈值</b>：
 *       <ul>
 *         <li>{@code triggerTurns > 0} 且有效未压缩轮数 &gt;= {@code triggerTurns}；</li>
 *         <li>{@code triggerChars > 0} 且有效历史总字符数 &gt;= {@code triggerChars}。</li>
 *       </ul>
 *   </li>
 * </ol>
 *
 * <p>两个阈值各自可设为 {@code 0} 以关闭该维度；两者都为 {@code 0} 表示完全禁用压缩。
 */
public final class CompactionPolicy {

    /** 默认保留前 3 轮（背景、目标与约束往往在开头定下） */
    public static final int DEFAULT_KEEP_HEAD = 3;

    /** 默认保留最近 10 轮（保持近期对话的精确细节） */
    public static final int DEFAULT_KEEP_TAIL = 10;

    /** 默认按轮数触发的阈值：聊满 30 轮把中间 17 轮（30 - 3 - 10）批量压缩一次 */
    public static final int DEFAULT_TRIGGER_TURNS = 30;

    /** 默认按字符数触发的阈值（约 60K–100K tokens，适配 128K 主流上下文窗口） */
    public static final int DEFAULT_TRIGGER_CHARS = 150_000;

    private static final CompactionPolicy DISABLED = new CompactionPolicy(0, 0, 0, 0);

    private static final CompactionPolicy DEFAULT = new CompactionPolicy(
            DEFAULT_KEEP_HEAD, DEFAULT_KEEP_TAIL, DEFAULT_TRIGGER_TURNS, DEFAULT_TRIGGER_CHARS);

    public final int keepHeadTurns;

    public final int keepTailTurns;

    public final int triggerTurns;

    public final int triggerChars;

    public CompactionPolicy(int keepHeadTurns, int keepTailTurns,
                            int triggerTurns, int triggerChars) {
        if (keepHeadTurns < 0) {
            throw new IllegalArgumentException("keepHeadTurns must be >= 0, got: " + keepHeadTurns);
        }
        if (keepTailTurns < 0) {
            throw new IllegalArgumentException("keepTailTurns must be >= 0, got: " + keepTailTurns);
        }
        if (triggerTurns < 0) {
            throw new IllegalArgumentException("triggerTurns must be >= 0, got: " + triggerTurns);
        }
        if (triggerChars < 0) {
            throw new IllegalArgumentException("triggerChars must be >= 0, got: " + triggerChars);
        }
        this.keepHeadTurns = keepHeadTurns;
        this.keepTailTurns = keepTailTurns;
        this.triggerTurns = triggerTurns;
        this.triggerChars = triggerChars;
    }

    /** 默认策略：保前 3 轮 + 最近 10 轮，满 30 轮或 150,000 字符触发压缩 */
    public static CompactionPolicy defaults() {
        return DEFAULT;
    }

    /** 禁用压缩 */
    public static CompactionPolicy disabled() {
        return DISABLED;
    }

    /** 是否启用了任一触发条件 */
    public boolean enabled() {
        return triggerTurns > 0 || triggerChars > 0;
    }

    /** 当前有效未压缩轮数与总字符数是否达到触发阈值 */
    public boolean shouldTrigger(int effectiveTurns, int effectiveChars) {
        if (triggerTurns > 0 && effectiveTurns >= triggerTurns) {
            return true;
        }
        return triggerChars > 0 && effectiveChars >= triggerChars;
    }

    @Override
    public String toString() {
        if (!enabled()) {
            return "CompactionPolicy(disabled)";
        }
        return "CompactionPolicy(keepHead=" + keepHeadTurns
                + ", keepTail=" + keepTailTurns
                + ", triggerTurns=" + triggerTurns
                + ", triggerChars=" + triggerChars + ")";
    }

}
