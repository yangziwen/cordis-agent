# 服务、接口与客户端参考

本页是 `AgentServer`（HTTP / SSE / Web 控制台）与 `AgentCli` 的完整使用参考。服务化设计原理可对照 [第 12 章 · 服务化与可观测](../course/12-serving.md)。

---

## 启动参数一览

```bash
export CORDIS_JAVA_API_KEY=<你的 API Key>
export CORDIS_JAVA_BASE_URL=https://api.deepseek.com   # 可选，默认 https://api.deepseek.com（任意 OpenAI 兼容网关均可）
java -jar target/cordis-java.jar server [选项]         # 绿色包等价于 ./bin/cordis server [选项]
```

| 参数 | 默认 | 说明 |
|---|---|---|
| `--port` | 8787 | `0` = 系统分配 |
| `--bind` | 127.0.0.1 | 绑定地址 |
| `--root` | `./agent-workspace` | 工作区（文件系统沙箱边界） |
| `--memory <file>` | `~/.cordis/workspaces/<目录名>-<8位hash>/memory.db` | SQLite 记忆库路径（对应 `CORDIS_JAVA_MEMORY`）。默认按工作区真实路径隔离并物理脱离工作区；若未指定且工作区内已存在老库 `<root>/memory.db`，自动沿用 |
| `--skills` | `<root>/skills` | 技能目录 |
| `--allow-write` | 关闭 | 未指定时写与删除全部被拒 |
| `--allow-host <h>` | 无 | 主机白名单，可重复指定；`*` 表示全部放行（仅建议本地调试）。http 与浏览器共用，**本身不装配 http 工具** |
| `--enable-http` | 关闭 | 装配 `http_get`/`http_post`；**不写就不装配**。单独写时策略为 deny-all（工具在但所有请求都被拒，`/health` 的 `httpScope=deny-all`），再配 `--allow-host` 才放行 |
| `--enable-cdp` | 关闭 | 装配 8 个 `cdp_*` 工具（纯 CDP 浏览器引擎，不依赖 node）；导航策略复用 `--allow-host` |
| `--cdp-chrome <path>` | 自动探测 | CDP 引擎用的 Chrome / Chromium / Edge 可执行文件（也可用环境变量 `CORDIS_JAVA_CDP_CHROME`） |
| `--cdp-remote <url>` | 无 | CDP 引擎不启动本地 Chrome，连到外部已运行的浏览器（`http://host:9222`、`host:9222` 或 `ws://...`）；与 `--cdp-chrome` / `--cdp-headful` 互斥；关服务只断连接、不杀对端浏览器 |
| `--cdp-headful` | 无头模式 | CDP 引擎以有界面模式启动 Chrome，便于观察 |
| `--allow-exec <prog>` | 无 | 允许模型执行的本机程序名，可重复（`/usr/bin/python3` 会被归一成 `python3`；不接受 `*`）。未配置时不装配 `run_script` |
| `--exec-timeout` | 60000 | 单次执行超时；到点先 TERM 再 KILL，按 ppid 从叶子到根清理整棵树 |
| `--exec-approve` | 关闭 | 命令执行前挂在网页控制台或 CLI 上等人确认（默认 120s 无回应即拒绝）。只在白名单内部生效，必须搭配至少一个 `--allow-exec`；绑非回环地址时 banner 会告警 |
| `--max-steps` | 64 | 单次对话的模型轮数上限；打满后**强制收尾**——不带工具清单再问一次出总结，`stopReason` 仍为 `MAX_STEPS` |
| `--max-tokens` | 0（不下发） | 单次响应的输出上限（对应 `CORDIS_JAVA_MAX_TOKENS`）；0 表示由网关默认值决定 |
| `--compact-keep-head` | 3 | 上下文压缩：保留前 N 轮原文（背景、目标与约束通常在开头定下） |
| `--compact-keep-tail` | 10 | 上下文压缩：保留最近 N 轮原文（维持近期对话的精确细节） |
| `--compact-trigger-turns` | 30 | 上下文压缩触发轮数阈值（有效未压缩轮数 ≥ 该值且存在中间段时触发）；`0` 表示关闭按轮触发 |
| `--compact-trigger-chars` | 150000 | 上下文压缩触发字符阈值（有效历史总字符数 ≥ 该值且存在中间段时触发）；`0` 表示关闭按字符触发 |
| `--no-compact` | 关闭（即默认启用压缩） | 完全关闭上下文压缩 |
| `--debug` | 关闭 | 观测模式：SSE 推 `stats` 帧（每次模型调用的历史文本量，按 system/user/assistant/tool 分桶，字符口径），`final` 帧与一次性 JSON 附 `requestCharsByStep` 与 `finalRequestChars` |
| `--model` `--base-url` | `deepseek-flash` / `https://api.deepseek.com` | 模型名与 OpenAI 兼容网关地址，见 `--help` |
| `--config <file>` / `-c` | 自动探测 | 指定配置文件（也可用环境变量 `CORDIS_CONFIG`）；未指定时自动查找 `<cordis.home>/cordis.config`（绿色包根目录）或 `./cordis.config` |
| `--no-config` | 关闭 | 临时忽略配置文件，不自动加载 `cordis.config` |

---

## 把参数放进 cordis.config

启动参数不必每次都敲在命令行上，`AgentServer` 原生读取配置文件（绿色包优先找安装根目录的 `cordis.config`，否则找当前目录 `./cordis.config`）：

```bash
# cordis.config —— 键名就是命令行参数去掉 -- 的部分，# 开头整行注释
port = 8787
bind = 127.0.0.1
root = ~/agent-ws                # root / memory / skills 会展开开头的 ~
# memory = ~/.cordis/memory.db   # 可选：自定义记忆库路径；不设则按工作区隔离在 ~/.cordis/workspaces/<目录>-<hash>/memory.db
model = deepseek-flash
base-url = https://api.deepseek.com
allow-host = *.corp.com, api.example.com   # 逗号分隔，也可分多行写；http 与浏览器共用的白名单
enable-http = true               # 装配 http 工具（不写则不装配；单独写=全拒，配 allow-host 才放行）
enable-cdp = true                # 纯 CDP 浏览器引擎（cdp_* 工具，无需 node）
# cdp-remote = http://browser:9222   # 连外部已运行的浏览器（与 cdp-chrome / cdp-headful 互斥）
allow-write = true
debug = false
```

支持的配置键：`port`、`bind`、`root`、`memory`、`skills`、`model`、`base-url`、`max-steps`、`max-tokens`、`exec-timeout`、`compact-keep-head`、`compact-keep-tail`、`compact-trigger-turns`、`compact-trigger-chars`、`allow-host`、`allow-exec`、`enable-http`、`enable-cdp`、`cdp-chrome`、`cdp-remote`、`cdp-headful`、`exec-approve`、`no-compact`、`allow-write`、`debug`。

```bash
java -jar target/cordis-java.jar server                      # 全部按当前目录 cordis.config 来
java -jar target/cordis-java.jar server --port 9000          # 命令行覆盖文件里的 port
java -jar target/cordis-java.jar server --config /tmp/x.cfg  # 或用环境变量 CORDIS_CONFIG
java -jar target/cordis-java.jar server --no-config          # 临时忽略配置文件
```

优先级从高到低：**命令行 → `cordis.config` → 环境变量 → 程序默认值**。三个边界行为：

1. **只有 `server` 子命令读配置**（`cli` 的选项集不同）。
2. **布尔项只能靠文件关掉**（`--enable-cdp` 类开关出现即置 `true`，要临时关闭可改文件或加 `--no-config`）。
3. **`--allow-host` / `--allow-exec` 是累加的**（配置文件与命令行列表合并而非覆盖）。

---

## 会话记忆与上下文压缩

会话历史默认按工作区真实路径隔离落在 **`~/.cordis/workspaces/<目录名>-<8位hash>/memory.db`**（SQLite 文件），物理脱离工作区沙箱，重启进程以同一 `--root` 启动会自动命中同一份库而不丢历史。

- **自定义路径**：可通过 `--memory <file>`、`CORDIS_JAVA_MEMORY` 或 `cordis.config` 中的 `memory = ...` 覆盖（如多工作区共享单库）。
- **老工作区兼容**：未显式指定 `--memory` 时，若检测到工作区内已存在历史遗留的 `<root>/memory.db`，自动沿用并在日志与 banner 中给出迁移提示。
- **防误删硬保护**：即使记忆库位于工作区内且开启 `--allow-write`，`AgentServer` 仍在 `ApprovalGate` 层硬拒绝针对当前记忆库及其 `-wal` / `-shm` / `-journal` 附属文件的写、改、删操作。
- **问答主干（`qa=1`）**：所有消息全文落库，但每轮重发给模型的只有 `qa=1` 问答主干，工具返回的大段原文不再反复计 token（详见 [第 09 章](../course/09-memory.md)）。
- **滚动上下文压缩**：长会话达到双阈值 OR（有效轮数 ≥ 30 或有效字符数 ≥ 150,000）时，`ContextCompactor` 将发给模型的历史整理为「前 3 轮原文 + AI 滚动摘要 + 最近 10 轮原文」，摘要持久化在 `session_summaries` 表，不删 `messages` 原文，压缩失败自动降级（详见 [第 10 章](../course/10-context-budget.md)）。

---

## HTTP / SSE 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/` | 网页控制台（单文件 HTML，与 API 同源；classpath 资源 `web/index.html`） |
| GET | `/health` | 模型、网关（`baseUrl`）、凭证状态（`authReady` / `authConfigurable`）、记忆文件（`memory`）、可见工具、技能数、写入策略、会话数、`maxSteps`/`maxTokens`、`compact*`、`http`/`httpScope`（`all`\|`allowlist`\|`deny-all`）、`cdpBrowser`/`cdpScope`/`cdpPages`/`cdpMode`（`local`\|`remote`）/`cdpRemote`/`cdpConnected`、`exec`/`execScope`/`execAllow`/`execTree`/`execApprove`（开启人审时含 `execApproveTimeoutMs`、`execPending`） |
| POST | `/auth` | `{"apiKey":"...","baseUrl":"可选","model":"可选"}` 以 `max_tokens=1` 实测校验后在内存中热更新凭证/网关/模型（不落盘、不回显 Key；已就绪时 `apiKey` 留空可沿用内存现有 Key） |
| POST | `/chat` | `{"session":"可选","message":"...","stream":false}` → `{"session","answer","stopReason","steps","toolCalls","elapsedMs","events"}` |
| POST | `/chat` | 加 `"stream":true` 或 `Accept: text/event-stream` → 逐帧 `data: {"type":...}` |
| GET | `/stream?session=<id>[&runId=<runId>]` | 断线续接正在运行的 SSE 流（先重放已缓冲事件，再实时续传；无活跃轮次时返回 `204`） |
| POST | `/reset` | `{"session":"..."}` 删除该会话的库内历史（等当前轮次跑完并落库后再删） |
| POST | `/stop` | `{"session":"..."}` → `{"session","stopping":true|false}` 打断该会话正在跑的一轮；被打断请求以 `stopReason:CANCELLED` 收尾 |
| POST | `/history` | `{"session":"..."}` → `{"session","count","messages":[{"role","content"}],"running":true|false,"runId?","activeMessage?"}` 回放问答主干（`qa=1`）；运行中时返回基线历史及活跃轮次信息 |
| GET | `/sessions` | → `{"count","sessions":[{"id","title","createdAt","updatedAt","messages","running"}]}` 会话列表，最近活跃在前；尚未落库的新会话运行中也会顶在最前 |
| GET | `/vendor/<asset>` | 页面依赖的静态资源白名单（`marked.umd.js`、`logo.png`），带一天缓存 |
| GET | `/files?path=素材` | → `{"path","entries":[{"name","type":"dir|file","sizeBytes"}]}` 列一层目录（不递归），走工作区沙箱 |
| POST | `/reveal` | `{"path":"素材/产品说明.md"}` 调用系统文件管理器定位该项；走同一沙箱，越界 400、不存在 404 |
| GET / HEAD | `/media?path=素材/架构图.png` | 按白名单 MIME 供出工作区图片（png/jpg/jpeg/gif/webp/svg/bmp/ico/avif，≤ 32 MB）；SVG 附 CSP sandbox；HEAD 回 `X-Media-Size` |
| GET | `/approvals` | 待审命令队列；未开 `--exec-approve` 时回 400 |
| POST | `/approvals` | `{"id":"...","allow":true}` 提交允许/拒绝；id 未知或已判过回 404 |

**SSE 帧类型**：`compacted`（触发压缩）、`step`（第 n 轮 + 工具数）、`delta`（流式文本分片）、`stats`（仅 `--debug`）、`tool_start`、`tool`、`final`（`stopReason` 为 `ANSWERED` / `MAX_STEPS` / `CANCELLED`）、`error`。

### 打断与并发模型

- **`POST /stop`**：置取消标记并立即返回；粒度是**轮**，当前正在进行的模型调用或工具执行返回后在轮次边界退出，保证历史停在 `tool_calls` 与 `tool` 结果配对完整的位置，已跑出的步骤照样落库。
- **并发模型**：`SessionService` 为每个 `sessionId` 维护引用计数的 `ReentrantLock`，同一会话串行、不同会话真并发；过程事件走每次 run 独立的 `AgentListener`，天然按次隔离。

---

## AgentCli

```bash
java -jar target/cordis-java.jar cli [url] [--no-stream] [--session id] [--resume]
```

默认读取 SSE 逐帧输出；`--no-stream` 回退一次性 JSON；`--session` 指定会话；`--resume` 续用上次保存的 session id（存在当前目录 `.agent-cli-session`）；内置命令：`/help` `/health` `/history` `/reset` `/approve` `/deny` `/exit`。

- **执行审批无需开关**：守护线程自动轮询 `GET /approvals`（服务端未开审批时收到 400 自动降频保持沉默）。命令待审时终端直接提示 `允许执行? [y/N]`（仅明确 `y`/`yes` 放行，回车即拒；管道模式下退回 `/approve` / `/deny`）。
- **Ctrl-C 打断**：对话进行中按 Ctrl-C 会向服务端发 `POST /stop` 并读完收尾帧后回到提示符（避免服务端感知不到断连白烧 token）；空闲时按 Ctrl-C 退出；对话中连按两下直接 `exit 130`。

---

## 网页控制台

服务启动后访问 `http://127.0.0.1:8787/` 即是同源单文件网页控制台（`src/main/resources/web/index.html`，零前端构建、无 CORS、离线可用）：

- **左栏（历史会话）**：按最近活跃排序，支持切换会话、单条删除、批量选择与批量删除、新建会话，运行中的会话标出「运行中」；当前 `sessionId` 存 `localStorage`（`cordis.session`）。
- **中间栏（对话区）**：
  - 顶部状态摘要展示当前模型、工具数、技能数、写入策略、CDP 浏览器模式与范围、HTTP 出网、命令执行/人审、上下文压缩与 debug 状态（鼠标悬停可看含网关、记忆库路径与完整配置项的详情）；右侧提供「**更改模型**」按钮，可随时热切换模型、网关地址或 API Key；
  - **无 Key 启动引导**：若启动时未设置 `CORDIS_JAVA_API_KEY`，打开页面后会自动弹出不可关闭的全屏遮罩要求录入 API Key（同时可修改 `baseUrl` / `model`），经 `POST /auth`（`max_tokens=1` 实测）校验通过后放行，凭证仅存于服务端进程内存、不写本地磁盘或浏览器存储；
  - 终答渲染 Markdown（内置 `marked`，转义原始 HTML、`javascript:` 链接降级、外链 `noopener`），工具调用与结果折叠展示；
  - 对话运行中动态出现红色「停止」按钮（`POST /stop`）；**支持断线续接**：交互过程中刷新页面或切到其他会话再切回时，自动通过 `GET /stream` 重放已产生步骤与文本并继续接收后续流式输出；开启 `--debug` 显示逐轮请求字符数曲线与峰值；开启 `--exec-approve` 在输入框上方弹出实时待审命令卡片；
  - 支持工作区图片直接渲染（`![说明](相对路径)` 自动改写为同源 `/media?path=...`）、截图工具卡片缩略图以及大图查看器（适应/1:1、←/→ 翻图、复制路径、下载）。
- **右栏（工作区文件树）**：按需逐层展开，每轮收尾自动刷新并保持已展开目录状态；悬停支持「前往」调用系统文件管理器定位，图片行点击直接预览。窄屏（≤ 960px）自动折叠为抽屉。

---

## 在自有 Java 代码中嵌入装配

不启动 `AgentServer`、直接把 `cordis-java` 作为库嵌入时的最小装配：

```java
Context root = Context.root();   // 内置 Scheduler：cordis-main-loop + cordis-worker

// 能力：SQLite + 文件系统（写操作默认拒绝，须显式提供 ApprovalGate）
root.registry.use(SqlitePlugin.INSTANCE, Maps.of("url", "jdbc:sqlite::memory:")).await().join();
root.registry.use(FileSystemPlugin.INSTANCE, Maps.of(
        "root", "/tmp/agent-ws",
        "approval", (ApprovalGate) request -> true)).await().join(); // 生产环境应替换为真实审批实现

// agent：需要一个 LlmClient 实现
root.registry.use(AgentPlugin.INSTANCE, Maps.of(
        "llm", new OpenAiLlmClient("https://api.deepseek.com", apiKey, "deepseek-flash"),
        "maxSteps", 64,
        "system", "你是一个谨慎的助手")).await().join();

// 工具：依赖均声明在各自组件的 inject() 中；每个工具对应一个 fiber，dispose 即下线
root.registry.use(FileSystemTools.INSTANCE, Maps.of()).await().join();
root.registry.use(new ToolComponent(new MyTool()), Maps.of()).await().join(); // 自定义工具采用相同方式

// 全部就绪后直接运行 loop（history 必须是可变列表，loop 会向其中追加消息）
AgentService agent = root.get("agent");
AgentResult result = agent.run(new ArrayList<>(), "读一下 README.md").completion().join();
```

> 一次装齐 agent + 会话层 + 文件/技能工具可用 `AgentKitPlugin`；出网能力用 `HttpKitPlugin`、命令执行能力用 `ShellKitPlugin`（`policy` 为空时自动空转不装配）。
