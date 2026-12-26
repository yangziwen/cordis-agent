# 12 · 服务化与可观测

## 12.1 装配：把零件装成一个进程

到这一章，所有零件都有了。剩下的事是决定「装哪些、什么顺序、以什么形式暴露出去」。

`AgentServer.start()` 就是这个决定，读起来像一份清单：

```java
ctx = Context.root();
fibers.add(ctx.registry.use(FileSystemPlugin.INSTANCE, ...).await().join());
fibers.add(ctx.registry.use(SkillPlugin.INSTANCE, ...).await().join());
fibers.add(ctx.registry.use(SqlitePlugin.INSTANCE, ...).await().join());
// 依赖 sqlite 由 MemoryPlugin.inject() 声明，这里只给配置
fibers.add(ctx.registry.use(MemoryPlugin.INSTANCE, Maps.of()).await().join());
// 套装：agent + 会话层 + 文件工具 + 技能工具，一次装齐
fibers.add(ctx.registry.use(AgentKitPlugin.INSTANCE, ...).await().join());
// 套装自带开关：policy 为空时它们自己空转（模型看不到出网 / 命令执行工具）
fibers.add(ctx.registry.use(HttpKitPlugin.INSTANCE, ...).await().join());
if (config.execApprove())        { approvals = new ApprovalBoard(...); }
fibers.add(ctx.registry.use(ShellKitPlugin.INSTANCE, ...).await().join());
if (config.browser())            { /* BrowserPlugin + BrowserTools */ }
if (config.cdpBrowser())         { /* CdpBrowserPlugin + CdpTools */ }
```

五个要点：

**依赖不在装配处。** 每条 `use(...)` 只带配置，`filesystem` / `sqlite` / `agent.tools` 这些依赖由组件自己的 `inject()` 声明。装配清单因此只回答「装哪些、给什么配置」，不再重复每个插件的依赖知识——`ToolComponent` 的十个实例共用一条 `agent.tools` 声明，漏写也就无从谈起。

**`.await().join()` 让装配变成显式的顺序。** 第二章说过依赖驱动可以容忍任意顺序，但服务启动最好还是「装好了再往下走」——启动失败要在启动阶段暴露，而不是运行到第三次对话才发现 memory 没起来。

**可选能力是装配开关，不是配置开关。** 未开启 `--enable-http` 时 `config.httpPolicy()` 为 `null`，`HttpKitPlugin` 空转（不装 http 工具，模型看不到、不占预算）；同理未配置 `--allow-exec` 时 `ShellKitPlugin` 空转，未开 `--enable-browser` / `--enable-cdp` 时不装浏览器。`HttpKitPlugin` 与 `ShellKitPlugin` 把这条判断收进自己内部，宿主于是无条件 use 它们，不必再写 `if`。

**成套能力做成 kit。** 「一个能跑的 agent 需要哪几根 fiber」是知识，不该在每个宿主里重复一遍。`AgentKitPlugin` 装四根（agent / sessions / agent.fs / agent.skills），并通过 `Kits.ready` 逐个 await 后核对状态：**kit 是 ACTIVE 就保证这四根都 ACTIVE**，否则 kit 自己 FAILED 并把卡住的那根报出来。卸载同样整体生效——子 fiber 已注册成 kit fiber 的 effect，`dispose()` 一次级联摘干净。

**每个 fiber 都记着。** `AgentServer.close()` 会先关闭 `approvals`（立刻唤醒挂起等待人审的请求）、停掉 HTTP 服务，再遍历 `fibers` 逐个 `dispose()`，最后 `awaitIdle()` + `scheduler.shutdown()` 优雅收摊。

## 12.2 一次请求的全景走查

前面十一章拆了十几个零件，把它们穿成一条线看，一次带工具调用的流式对话经过的全部链路就是下面这张图：

```mermaid
sequenceDiagram
  participant U as Web UI / CLI
  participant H as AgentServer (HTTP)
  participant S as SessionService (worker)
  participant C as ContextCompactor
  participant A as AgentService + ToolPool
  participant L as OpenAiLlmClient (SSE)
  participant M as MemoryService (SQLite)

  U->>H: POST /chat {session, message, stream:true}
  H->>S: send(session, message, listener)
  S->>S: 加会话锁 Gate(session)
  S->>M: loadQaSync(session) 读问答主干
  S->>C: prepare(...) 检查轮数/字符阈值
  opt 超过阈值
    C->>L: 摘要中间轮次（失败则降级）
    C->>M: 保存到 session_summaries
    C-->>U: SSE compacted 帧
  end
  S->>A: runBlocking(history, input, listener)
  A-->>U: SSE step 帧（轮次 + 工具数）
  A->>L: chat(history, tools, system, onDelta)
  L-->>U: 逐片回调 SSE delta 帧
  L-->>A: LlmReply(tool_calls)
  A-->>U: SSE tool_start 帧
  A->>A: ToolPool 并发执行（走沙箱/白名单/人审）
  A-->>U: SSE tool 帧
  A->>L: 带工具结果再调一次模型
  L-->>U: 逐片回调 SSE delta 帧
  L-->>A: LlmReply(终答)
  S->>M: finally 事务落库（messages 全文 + qa 标记）
  S->>S: 释放会话锁
  H-->>U: SSE final 帧（权威终答 + 统计）
```

把这张图和前十一章对照：内核与 fiber 在启动期把所有参与方装好（02–04），能力层与工具守住权限和体积上限（05–06、10–11），循环与模型适配层负责多轮流式交互（07–08），会话与记忆保证并发安全、持久化与长会话可控（09–10）。

## 12.3 接口：端点一览

| 方法 | 路径 | 用途 |
|---|---|---|
| GET | `/`（及 `/index.html`） | 网页控制台（同源单文件 HTML，`web/index.html`） |
| GET | `/health` | 模型、工作区、记忆文件、可见工具、技能数、写入策略、会话数、http / browser / cdpBrowser / exec 及审批状态 |
| POST | `/chat` | `{"session","message","stream"}` → 一次性 JSON 或 SSE |
| POST | `/reset` | 删除该会话的库内历史（等当前轮次跑完再删，避免被落库写回） |
| POST | `/stop` | 打断该会话正在跑的一轮（`stopping:false` = 当时没在跑） |
| POST | `/history` | 回放问答主干（qa=1） |
| GET | `/sessions` | 会话列表（id、首问标题、消息数、创建/更新时间），最近活跃在前 |
| GET | `/files?path=...` | 列一层目录（不递归），供网页右侧文件树按需展开 |
| GET / HEAD | `/media?path=...` | 按白名单 MIME 供出工作区图片（≤32MB，SVG 加 CSP sandbox，HEAD 回 `X-Media-Size`） |
| GET / POST | `/approvals` | 查询待审命令与提交允许/拒绝决定（未开 `--exec-approve` 时回 400） |
| GET | `/vendor/<asset>` | 页面静态资源白名单（`marked.umd.js`、`logo.png` + 一天缓存）；markdown 渲染不走 CDN |
| POST | `/reveal` | 交给系统文件管理器打开该项所在的目录（访达 `open -R`）；路径先过同一套沙箱 |

`/health` 值得单独说：它把**安全状态**和**能力状态**都暴露出来了（默认只读、未开出网/浏览器/命令执行时示例）：

```json
{
  "status": "ok",
  "model": "deepseek-flash",
  "root": "/ws",
  "memory": "/home/user/.cordis/workspaces/ws-a1b2c3d4/memory.db",
  "skills": 3,
  "sessions": 2,
  "active": 0,
  "debug": false,
  "compact": "enabled",
  "compactKeepHead": 3,
  "compactKeepTail": 10,
  "compactTriggerTurns": 30,
  "compactTriggerChars": 150000,
  "write": "denied",
  "http": "disabled",
  "browser": "disabled",
  "cdpBrowser": "disabled",
  "exec": "disabled",
  "tools": ["delete_file", "edit_file", "grep", "list_dir", "read_file", "use_skill", "write_file"]
}
```

为什么 `write`、`http`、`browser`、`exec` 都要出现在健康检查里？因为最危险的状态是「你以为关着，其实开着」。让它在每次探活时都出现在你眼前。

## 12.4 流式：七种帧

```mermaid
sequenceDiagram
  participant C as 客户端
  participant S as AgentServer
  participant A as AgentService

  C->>S: POST /chat {stream:true}
  S-->>C: data: {"type":"compacted","summarizedTurns":18,"beforeChars":162400,"afterChars":31200}
  S-->>C: data: {"type":"step","index":1,"tools":7}
  S-->>C: data: {"type":"delta","text":"我先看一下文件…"}
  S-->>C: data: {"type":"tool_start","name":"read_file","arguments":"..."}
  S-->>C: data: {"type":"tool","name":"read_file","result":"..."}
  S-->>C: data: {"type":"step","index":2,"tools":7}
  S-->>C: data: {"type":"delta","text":"这个项目是"}
  S-->>C: data: {"type":"delta","text":" Cordis 的 Java 实现。"}
  S-->>C: data: {"type":"final","answer":"这个项目是 Cordis 的 Java 实现。","stopReason":"ANSWERED"}
```

| 帧 | 时机 | 客户端用途 |
|---|---|---|
| `compacted` | 本轮触发上下文压缩时（可选） | 提示已将中间若干轮压成摘要，并给出压缩前后字符数 |
| `step` | 进入第 n 轮 | 显示「第 n 轮」，并给出当前可见工具数（`index` + `tools`） |
| `delta` | 模型流式吐出文本分片 | 实时增量打印/渲染（若随后紧跟 `tool_start`，则将本轮前置文本归入过程区） |
| `tool_start` | 发出工具调用前 | 显示「正在调用…」及参数摘要（`name` + `arguments`） |
| `tool` | 工具返回 | 显示结果，或折叠起来 |
| `final` | 终答 | 结束，带权威 `answer`、`stopReason`、`steps`、`toolCalls`、`elapsedMs` |
| `error` | 异常 | 展示错误 |

服务端开 `--debug` 时多一种 `stats` 帧（每次模型调用前），字段是 `systemChars` / `historyChars`（user + assistant + tool 之和）/ 三个分桶 / `messages`。它是**观测**而非流程，字段随实现变化，所以按「可选帧」处理：客户端不认识就丢掉。网页控制台把它渲染成 `↳ 请求 1,234 字符历史 + system 320：user 18 · assistant 900 · tool 133 · 4 条`，正好能看出跨轮记忆与工具结果的增长。

`tool_start` 和 `tool` 分开，是因为它们的时间差可能很长（浏览器渲染好几秒）。没有 `tool_start`，用户会以为卡住了。

`step` 帧带着本轮轮次（`index`）与可见工具数量（`tools`），前端据此展示每轮状态变化——热插拔导致工具数量增减时也能直接看出来。

## 12.5 并发：锁只保护单个会话

agent 服务最容易写错的地方是并发。这里的策略收拢在 `SessionService` 里，只保护单个 `sessionId`：

```java
gate.lock.lock();
try {
    // 同一会话：从库加载问答主干 → 跑 loop → 全文落库
    List<LlmMessage> history = memory.loadQaSync(sessionId);
    ...
} finally {
    gate.lock.unlock();
}
```

- **同一会话串行**：`SessionService` 按 `sessionId` 分配引用计数的 `Gate`（`ReentrantLock`，归零即回收），同一会话的 `send` 与 `resetSync` 都在这把锁内排队，不会交错读写历史或并发踩同一个文件。
- **不同会话真并发**：各持一把会话锁，互不阻塞。
- **过程事件不经过锁**：每次 run 一个 `AgentListener`，天然按次隔离。

```mermaid
flowchart LR
  C1["会话 alice"] --> L1["Gate(alice).lock"]
  C2["会话 bob"] --> L2["Gate(bob).lock"]
  L1 --> P["扩展池 worker"]
  L2 --> P
  P --> T["agent loop"]
```

对比一下常见的错误做法：给整个 `/chat` 处理器加一把全局锁。那样并发度直接退化为 1，两个用户互相排队等模型——而锁本来只需要隔离同一个会话。

## 12.6 落库与单一事实来源

`SessionService` 在 `finally` 中负责收尾落库（`persistQuietly`），且**服务端不设常驻内存会话缓存**：

```java
try {
    result = agent.runBlocking(history, input, call, observer, stats);
} finally {
    persistQuietly(sessionId, history, before);   // 全文落库，失败只发 session/persist-error
}
```

两条规则：

1. **落库失败不影响答案**。答案已经给了用户，不该因为存储故障把整次响应变成 500；异常通过 `ctx.events.emit("session/persist-error", e)` 留痕。
2. **每轮直接从库读 `loadQaSync`**。历史上曾维护过一层内存缓存并在落库后裁剪为问答主干，但两份视图必须时刻保持一致；取消常驻缓存后，SQLite 成为唯一事实来源——进程重启前后行为完全一致，不存在「内存有、库里没有」或「重启后表现变了」的问题。

## 12.7 日志分层

一条原则：**程序输出走 stdout，运行期事件走 slf4j**。

| 输出者 | 通道 | 理由 |
|---|---|---|
| demo 的断言 | stdout | 输出格式就是契约，脚本 grep `[PASS]` |
| CLI | stdout | 它本身就是交互 UI |
| 启动 banner / 参数错误 | stdout / stderr + 非 0 退出码 | 面向人，且要让 shell 判断成功失败 |
| 框架运行期 | slf4j | 输出目标应该由装配方决定，库不该硬编码 stdout |

级别约定也值得抄：

| 级别 | 用在 |
|---|---|
| ERROR | 不可恢复：主循环任务抛出、fiber 挂载失败 |
| WARN | 降级但继续：监听器抛错、事务回滚失败、HTTP 500、浏览器预热失败 |
| INFO | 一次性生命周期事实：workspace 就绪、技能数、driver 启动耗时 |
| DEBUG | 高频诊断：连接建立、临时文件清理失败 |

一个反直觉的点：**「工具执行失败」是 WARN 还是 INFO？** 建议 INFO 甚至 DEBUG——在 agent 里工具失败是常态，会回填给模型自行处理。当成 ERROR 打日志，等于每天给自己制造几千条假警报。

## 12.8 优雅关闭

```java
public void shutdown() {
    mainLoop.shutdown();
    blockingPool.shutdown();
    if (!blockingPool.awaitTermination(5, TimeUnit.SECONDS)) blockingPool.shutdownNow();
    if (!mainLoop.awaitTermination(1, TimeUnit.SECONDS))   mainLoop.shutdownNow();
}
```

为什么不是直接 `shutdownNow`：插件卸载会把「关浏览器/关连接池」这类收尾动作 offload 出去，立刻中断等于在最脆弱的一步把连接掐断——Playwright 会留下脏 node 进程。

顺序也有讲究：先让扩展池收尾（5 秒），再关主循环（1 秒）。因为收尾任务需要主循环来调度。

## 12.9 CLI 与「会话即字符串」

`AgentCli` 默认走 SSE 逐帧输出，`--resume` 会读回上次的 session id（存在当前目录 `.agent-cli-session`）。

对话中按 Ctrl-C 打断这一轮：客户端接管 SIGINT，发 `POST /stop`，然后**继续读完**这条流再回到提示符。不接管也行——但默认 SIGINT 直接杀进程，服务端感知不到断连，会抱着这一轮跑到 `maxSteps`，白烧 token 还照样落库。空闲时 Ctrl-C 退出，连按两下直接 `exit 130`。

这个设计让「重启进程后继续聊」变得自然：会话的标识不在服务端内存里，而在客户端。服务端只认字符串。因此：

- 服务重启，客户端拿同一个 session 继续，历史从 `memory.db` 读回来；
- 同一用户换个终端，传同一个 session，接着聊；
- 想开新话题，不传 session 就行。

这是「无状态服务 + 有状态存储」的标准形态，代价是**客户端必须自己保管 session id**。

## 12.10 最小验证

```bash
# 完整端到端回归（38 条断言，含 SSE 流式、三会话并发、人审、压缩与记忆库防护）
java -cp target/cordis-java.jar cordis.demo.AgentServerDemo

# 或直接启动服务并用浏览器打开 http://127.0.0.1:8787/
export CORDIS_JAVA_APP_ID=<你的 API Key>
java -jar target/cordis-java.jar server --port 8787 --root ~/agent-ws
```

（若 `AgentServerDemo` 跑 Playwright 浏览器段，确保本机已有 `node >= 18` 或先执行 `./scripts/install-browser-deps.sh --dist target`；对应源码：`cordis.app.AgentServer`、`AgentCli`。）

## 12.11 代价

- **一个进程一个 workspace**。多租户需要多进程，或者用 `ctx.isolate` 做更复杂的隔离（当前没做）。
- **同步装配 + `.join()`**。启动时间等于最慢组件的初始化时间（浏览器预热 12 秒）。这是刻意的：宁可启动慢，不要带着半初始化的状态对外服务。
- **没有鉴权**。默认绑 `127.0.0.1`，这是唯一的保护。对外暴露必须先加一层。
- **没有请求队列**。并发上来后，扩展池会排队，客户端看到的是响应变慢而不是 429。

---

**下一章**：[13 · 验证与演进](13-verification.md) —— 怎么证明它是对的。
