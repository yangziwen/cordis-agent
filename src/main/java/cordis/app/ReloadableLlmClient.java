package cordis.app;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import cordis.agent.LlmClient;
import cordis.agent.LlmMessage;
import cordis.agent.LlmReply;
import cordis.agent.Tool;
import cordis.agent.llm.OpenAiLlmClient;
import cordis.core.Disposable;

/**
 * 支持运行时无 Key 启动与热切换模型的纯内存 {@link LlmClient} 包装（包内私有）。
 *
 * <p>核心约束：
 * <ul>
 *   <li>API Key <b>仅保存在当前 JVM 进程内存中</b>，不写文件、不落库、不打日志、不回显；</li>
 *   <li>启动时若未提供 {@code CORDIS_JAVA_API_KEY}，服务照常启动但处于未就绪态
 *       （{@link #isReady()} 为 {@code false}），前端弹出不可关闭遮罩要求录入；</li>
 *   <li>每次更新通过 {@link OpenAiLlmClient#verify()} 实测（{@code max_tokens=1}）通过后
 *       才原子切换，失败时完全保留原状态；</li>
 *   <li>已就绪状态下用户仅修改 {@code model} 或 {@code baseUrl} 时允许 {@code apiKey} 留空，
 *       自动沿用当前内存中的 Key。</li>
 * </ul>
 */
final class ReloadableLlmClient implements LlmClient, Disposable {

    private final int maxTokens;

    private final AtomicReference<Snapshot> current;

    private volatile boolean disposed;

    ReloadableLlmClient(String baseUrl, String apiKey, String model, int maxTokens) {
        this.maxTokens = maxTokens;
        String cleanUrl = normalize(baseUrl, AgentServer.DEFAULT_BASE_URL);
        String cleanModel = normalize(model, AgentServer.DEFAULT_MODEL);
        String cleanKey = trimToEmpty(apiKey);
        OpenAiLlmClient initial = cleanKey.isEmpty()
                ? null
                : new OpenAiLlmClient(cleanUrl, cleanKey, cleanModel, true, maxTokens);
        this.current = new AtomicReference<Snapshot>(
                new Snapshot(cleanUrl, cleanModel, cleanKey, initial));
    }

    boolean isReady() {
        Snapshot snap = current.get();
        return !disposed && snap != null && snap.client != null;
    }

    String baseUrl() {
        Snapshot snap = current.get();
        return snap == null ? "" : snap.baseUrl;
    }

    String model() {
        Snapshot snap = current.get();
        return snap == null ? "" : snap.model;
    }

    /**
     * 校验并热切换模型凭证/网关/模型名。校验失败时原状态保持不变。
     *
     * @param newApiKey  新 API Key；已就绪时可为空串（沿用内存中的现有 Key）
     * @param newBaseUrl 新网关地址；为空串时沿用当前 baseUrl
     * @param newModel   新模型名；为空串时沿用当前 model
     */
    synchronized void configureAndVerify(String newApiKey, String newBaseUrl, String newModel)
            throws IOException {
        if (disposed) {
            throw new IllegalStateException("server is closed");
        }
        Snapshot prev = current.get();
        String effectiveUrl = trimToEmpty(newBaseUrl).isEmpty()
                ? prev.baseUrl : trimToEmpty(newBaseUrl);
        String effectiveModel = trimToEmpty(newModel).isEmpty()
                ? prev.model : trimToEmpty(newModel);
        String effectiveKey = trimToEmpty(newApiKey).isEmpty()
                ? prev.apiKey : trimToEmpty(newApiKey);

        if (effectiveKey.isEmpty()) {
            throw new IllegalArgumentException("请输入 API Key");
        }
        if (effectiveUrl.isEmpty()
                || (!effectiveUrl.startsWith("http://") && !effectiveUrl.startsWith("https://"))) {
            throw new IllegalArgumentException("Base URL 必须以 http:// 或 https:// 开头");
        }
        if (effectiveModel.isEmpty()) {
            throw new IllegalArgumentException("模型名称不能为空");
        }

        OpenAiLlmClient candidate = new OpenAiLlmClient(
                effectiveUrl, effectiveKey, effectiveModel, true, maxTokens);
        try {
            candidate.verify();
        } catch (IOException e) {
            candidate.dispose();
            throw e;
        } catch (RuntimeException e) {
            candidate.dispose();
            throw e;
        }

        Snapshot next = new Snapshot(effectiveUrl, effectiveModel, effectiveKey, candidate);
        current.set(next);
        if (prev.client != null) {
            prev.client.dispose();
        }
    }

    @Override
    public LlmReply chat(List<LlmMessage> history, List<Tool> tools, String systemPrompt)
            throws Exception {
        return chat(history, tools, systemPrompt, null);
    }

    @Override
    public LlmReply chat(List<LlmMessage> history, List<Tool> tools, String systemPrompt,
                         Consumer<String> onDelta) throws Exception {
        if (disposed) {
            throw new IllegalStateException("llm client has been disposed");
        }
        OpenAiLlmClient delegate = current.get().client;
        if (delegate == null) {
            throw new IllegalStateException("未配置 API Key，请先在网页控制台录入");
        }
        return delegate.chat(history, tools, systemPrompt, onDelta);
    }

    @Override
    public synchronized void dispose() {
        if (disposed) {
            return;
        }
        disposed = true;
        Snapshot prev = current.getAndSet(new Snapshot("", "", "", null));
        if (prev != null && prev.client != null) {
            prev.client.dispose();
        }
    }

    @Override
    public String toString() {
        Snapshot snap = current.get();
        return "ReloadableLlmClient(" + (snap == null ? "-" : snap.model)
                + ", ready=" + isReady() + ")";
    }

    private static String trimToEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    private static String normalize(String s, String fallback) {
        String clean = trimToEmpty(s);
        return clean.isEmpty() ? fallback : clean;
    }

    private static final class Snapshot {

        final String baseUrl;

        final String model;

        final String apiKey;

        final OpenAiLlmClient client;

        Snapshot(String baseUrl, String model, String apiKey, OpenAiLlmClient client) {
            this.baseUrl = baseUrl;
            this.model = model;
            this.apiKey = apiKey;
            this.client = client;
        }

    }

}
