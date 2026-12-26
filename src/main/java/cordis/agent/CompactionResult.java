package cordis.agent;

/**
 * 一次上下文压缩的观测结果：供 {@link AgentListener#onCompacted}、SSE 帧与事件日志使用。
 */
public final class CompactionResult {

    /** 本次新并入摘要的中间轮数 */
    public final int summarizedTurns;

    /** 保留的头部轮数 */
    public final int keptHeadTurns;

    /** 保留的尾部轮数 */
    public final int keptTailTurns;

    /** 压缩前有效历史总字符数 */
    public final int beforeChars;

    /** 压缩后有效历史总字符数（含新摘要） */
    public final int afterChars;

    /** 最新摘要本身的字符数 */
    public final int summaryChars;

    public CompactionResult(int summarizedTurns, int keptHeadTurns, int keptTailTurns,
                            int beforeChars, int afterChars, int summaryChars) {
        this.summarizedTurns = summarizedTurns;
        this.keptHeadTurns = keptHeadTurns;
        this.keptTailTurns = keptTailTurns;
        this.beforeChars = beforeChars;
        this.afterChars = afterChars;
        this.summaryChars = summaryChars;
    }

    @Override
    public String toString() {
        return "CompactionResult(summarized=" + summarizedTurns
                + ", head=" + keptHeadTurns
                + ", tail=" + keptTailTurns
                + ", chars=" + beforeChars + "->" + afterChars + ")";
    }

}
