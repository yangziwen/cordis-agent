package cordis.agent.browser.cdp;

import com.fasterxml.jackson.databind.JsonNode;

import cordis.agent.Tool;
import cordis.agent.browser.Json;
import cordis.agent.browser.SnapshotJson;
import cordis.browser.PageSnapshot;
import cordis.browser.cdp.CdpBrowserService;

/**
 * {@code cdp_open}：用纯 CDP 引擎打开网页，返回带 {@code [ref=eN]} 的无障碍树首屏快照。
 */
final class CdpOpenTool implements Tool {

    private final CdpBrowserService cdp;

    CdpOpenTool(CdpBrowserService cdp) {
        this.cdp = cdp;
    }

    @Override
    public String name() {
        return "cdp_open";
    }

    @Override
    public String description() {
        return "用纯 CDP 浏览器引擎（直连 Chrome DevTools Protocol）打开网页，"
                + "返回页面标题、地址和带 [ref=eN] 的无障碍树快照。"
                + "只有白名单内的 http/https 地址能打开。";
    }

    @Override
    public String parametersSchema() {
        return "{\"type\":\"object\",\"properties\":{"
                + "\"url\":{\"type\":\"string\",\"description\":\"完整的 http/https 地址\"},"
                + "\"waitMs\":{\"type\":\"integer\",\"description\":"
                + "\"导航完成后额外等待的毫秒数，SPA 建议 1500~3000，默认 1000\"}},"
                + "\"required\":[\"url\"]}";
    }

    @Override
    public String run(String arguments) throws Exception {
        JsonNode args = Json.MAPPER.readTree(arguments);
        PageSnapshot snapshot = cdp.openSync(Json.required(args, "url"),
                args.path("waitMs").asLong(1000));
        return Json.MAPPER.writeValueAsString(SnapshotJson.encode(snapshot));
    }

}
