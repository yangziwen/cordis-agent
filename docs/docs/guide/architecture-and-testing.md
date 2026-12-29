# 架构速查、安全与验证清单

本页汇总项目包结构、工具清单、线程/日志/安全规范、完整测试与 Demo 回归矩阵以及依赖选型。各层背后的设计原理与取舍请直接阅读 [13 章教程](../course/README.md)。

---

## 分层与包结构

依赖方向严格向下，能力层不感知 Agent，wire 协议不进入内核与顶层 `cordis.agent`：

| 包 | 角色 | 主要类 | 对应教程 |
|---|---|---|---|
| `cordis.core` | 内核 | `Context` `Fiber` `Registry` `Scheduler` `Promise` `Deferred` `EventsService` `Service` `Component` | [02](../course/02-kernel-why.md) · [03](../course/03-thread-model.md) · [04](../course/04-promise-and-events.md) |
| `cordis.util` | 工具 | `Maps` `Sets`（Java 8 集合构造辅助） | — |
| `cordis.sqlite` | 能力 | `SqliteService` `SqlitePlugin` | [05](../course/05-capability-layer.md) |
| `cordis.http` | 能力 | `HttpService` `HttpPlugin` `SseParser` `SseCall` `HttpAccessPolicy` | [04](../course/04-promise-and-events.md) · [05](../course/05-capability-layer.md) |
| `cordis.fs` | 能力 | `FileSystemService` `FileSystemPlugin` `PathScope` `ApprovalGate` | [05](../course/05-capability-layer.md) · [11](../course/11-safety.md) |
| `cordis.skill` | 能力 | `SkillService` `SkillPlugin` `Skill` | [05](../course/05-capability-layer.md) · [10](../course/10-context-budget.md) |
| `cordis.browser` / `cordis.browser.cdp` | 能力 | `PageSnapshot` `CdpBrowserService` `CdpBrowserPlugin` `CdpConnection`（纯 CDP，不依赖 node） | [05](../course/05-capability-layer.md) · [10](../course/10-context-budget.md) |
| `cordis.shell` | 能力 | `ShellService` `ShellPlugin` `ExecRequest` `ExecResult` `CommandPolicy` `ApprovalBoard` | [11](../course/11-safety.md) |
| `cordis.agent` | 编排 | `AgentService` `ToolService` `SessionService` `MemoryService` `ContextCompactor` `CompactionPolicy` | [06](../course/06-tool-contract.md) · [07](../course/07-agent-loop.md) · [09](../course/09-memory.md) |
| `cordis.agent.kit` | 套装 | `AgentKitPlugin` `HttpKitPlugin` `ShellKitPlugin` `Kits` | [12](../course/12-serving.md) |
| `cordis.agent.llm` | wire | `OpenAiLlmClient` | [08](../course/08-llm-wire.md) |
| `cordis.agent.fs / http / skill / shell / browser.cdp` | 适配 | 各工具类 + `*Tools` 组件 | [06](../course/06-tool-contract.md) |
| `cordis.app` | 应用 | `Launcher` `AgentServer` `AgentCli` `WorkspaceInitializer` | [12](../course/12-serving.md) |
| `cordis.demo` | 验证 | 15 个可执行验证 demo | [13](../course/13-verification.md) |

---

## 内置工具清单

所有工具均为能力层的薄封装（解析参数 → 调用 `*Sync` → 输出 JSON），依赖由各自组件的 `inject()` 声明：

| 工具 | 所属组件 | 依赖能力 | 作用 |
|---|---|---|---|
| `list_dir` `read_file` `write_file` `edit_file` `delete_file` `grep` | `agent.fs` | `filesystem` | 沙箱内读写、按行读、精确替换、删除（不递归）、正则搜索 |
| `http_get` `http_post` | `agent.http` | `http` | 过白名单的 HTTP 调用，重定向逐跳校验 |
| `cdp_open` `cdp_snapshot` `cdp_click` `cdp_type` `cdp_press` `cdp_wait` `cdp_screenshot` `cdp_close` | `agent.cdp` | `cdp.browser` | 纯 CDP 浏览器操作：打开页面、取 `[ref=eN]` 无障碍树快照、点击/输入/按键、等待、截图、关页 |
| `run_script` | `agent.shell` | `shell` | 工作区内执行已落盘脚本（argv 不经 shell、禁 `-c` 内联、环境清洗、超时杀进程树、输出截断） |
| `use_skill` | `agent.skills` | `skills` | 按名称分窗口加载技能正文（清单由 `SystemProvider` 拼进 system） |

---

## 线程模型、日志与安全模型

### 插件编码四条铁律

1. **主循环只做决策**：阻塞操作一律 `scheduler.offload(...)` 或走原生异步回调（如 OkHttp `enqueue`）。
2. **`Service` 构造必须在主循环**（`ctx.provide` 会 fail-fast 断言），故 `applyAsync` 始终为「扩展池准备 → `then` 回主循环构造」。
3. **`*Sync` 只能在 worker 上调用**，在主循环调用会立即抛出异常。
4. **清理逻辑交给 effect**：`apply` 返回的 `Disposable` 与 `ctx.on(...)` 的返回值均随 fiber 卸载逆序回收。

### 日志约定

- **命令行输出（stdout/stderr）**：Demo 断言、`AgentCli` 交互界面、`AgentServer` 启动 banner / `--help` / 参数报错。
- **运行期事件（slf4j）**：核心与能力层全部走 `slf4j-api`；`slf4j-simple` 仅为 `runtime` 默认绑定，作为库嵌入时可无痛替换为 logback / log4j2。生产建议开启时间戳：

```bash
java -Dorg.slf4j.simpleLogger.showDateTime=true \
     -Dorg.slf4j.simpleLogger.dateTimeFormat='yyyy-MM-dd HH:mm:ss.SSS' \
     -jar target/cordis-java.jar server
```

### 安全关口（默认全部关闭）

| 关口 | 默认 | 启用方式 |
|---|---|---|
| 文件写入 / 删除 | 拒绝一切 | `--allow-write`，或装配时传自定义 `ApprovalGate` |
| 文件读取范围 | 工作区沙箱 | `FileSystemPlugin` 的 `root`（词法 + `toRealPath` 符号链接双校验） |
| 记忆库防误删 | 物理脱离工作区（`~/.cordis/workspaces/...`）+ 写删硬保护 | 即使位于工作区内且开 `--allow-write`，仍硬拒删改 `memory.db` 及 `-wal`/`-shm`/`-journal` |
| HTTP 出网 | 不装配工具；单开仍 deny-all | `--enable-http` + `--allow-host`（重定向逐跳校验） |
| 浏览器导航 | 不装配工具；装配后仍 deny-all | `--enable-cdp` + `--allow-host`（与 HTTP 共用白名单；永久拒绝 `file://` / `data:`） |
| 执行本机进程 | 不装配工具 | `--allow-exec <program>`（argv 不经 shell、禁 `-c` 内联、清空敏感环境变量） |
| 命令人审 | 不审 | `--exec-approve`（挂在 Web 控制台或 CLI 等待人工确认，120s 超时自动拒绝） |

---

## 验证与回归

### 单元测试（JUnit 4）

核心模块均配有离线、确定性的 JUnit 4 单元测试（12 个测试类、38 条用例，不依赖外网、浏览器或真实 API Key，`test` scope 不进入发布 jar）：

```bash
mvn test
```

| 测试类 | 覆盖模块与要点 |
|---|---|
| `CoreLifecycleTest` | `cordis.core`：依赖驱动挂载/级联卸载/恢复、effect 逆序回收、`isolate` 多租户隔离、`Promise`/`Deferred` 组合子与主循环 `join` 防死锁、`EventsService` 派发 |
| `FileSystemServiceTest` | `cordis.fs`：词法与符号链接沙箱、按行读取、二进制拒读、默认拒绝审批、`edit` 唯一匹配、禁止删非空目录/根、`grep` |
| `HttpCoreTest` | `cordis.http`：`HttpAccessPolicy` 精确/通配/端口/协议白名单、`SseParser` 多行拼接/注释忽略/`flush` |
| `HttpCallerTest` | `cordis.agent.http`：GET/POST 回显、302 重定向逐跳白名单校验（防内网绕过）、重定向次数上限、大响应截断与二进制标记 |
| `SkillServiceTest` | `cordis.skill`：目录扫描、元数据退化、`systemSection` 清单、字节窗口续读、未知技能提示 |
| `ShellPolicyAndServiceTest` | `cordis.shell`：`CommandPolicy` 白名单、工作区脚本沙箱、禁 `-c` 内联、环境变量清洗、超时控制、`ApprovalBoard` 允许/拒绝/超时/关闭唤醒 |
| `SqliteServiceTest` | `cordis.sqlite`：两段式异步初始化、参数化查询、事务提交与异常回滚 |
| `OpenAiLlmClientTest` | `cordis.agent.llm`：流式 `delta` 透传与 `tool_calls` 分片聚合、缺 `[DONE]` `flush`、非流式解析、`length`/`content_filter`/200 流内 error/半截 JSON 参数/缺 `id` 拦截 |
| `AgentCoreTest` | `cordis.agent`：`ToolCallAggregator` 乱序分片聚合、`ToolCallCodec` 编解码、`ToolError` JSON 转义、`ToolService` 热插拔、`AgentService` 并发工具/流式 `delta`/异常回填/`maxSteps` 强制收尾/轮间取消 |
| `MemoryAndCompactionTest` | `cordis.agent`：`CompactionPolicy` 阈值与校验、`MemoryService` `qa` 主干分离与尾部自修复、`SessionService` 同会话串行与跨会话并发、`ContextCompactor` 滚动压缩与失败降级 |
| `KitAndToolAdaptersTest` | `cordis.agent.kit` / 工具适配：`AgentKitPlugin` 级联装配卸载、`HttpKitPlugin`/`ShellKitPlugin` 按 policy 空转与挂载、`run_script` 拒绝转 JSON、`use_skill` 窗口续读与自纠错 |
| `ServerConfigTest` | `cordis.app`：`ServerConfig.parse` 全参数与 `cordis.config` 解析、互斥校验、`defaultExternalMemoryPath` 路径确定性与清洗 |
| `RunStreamHubTest` | `cordis.app`：流式事件缓冲与 `delta` 合并、多订阅广播与断连退订、`GET /stream` 刷新续接闭环 |
| `RuntimeAuthTest` | `cordis.app`：无 Key 启动拦截、内存态 `POST /auth`（`max_tokens=1` 实测校验）、不回显 Key 及运行期切换模型 |

### 端到端 Demo 回归

15 个可执行 demo 覆盖 HTTP / 纯 CDP 浏览器 / `AgentServer` 等端到端装配场景（均不依赖 node，`CdpBrowserToolDemo` 与 `AgentServerDemo` 仅需本机有 Chrome / Chromium / Edge）：

```bash
for d in LifecycleDemo TenantDemo HttpDemo SqliteDemo SseDemo AgentDemo MemoryDemo \
         AgentHardeningDemo FsAgentDemo SkillAgentDemo ShellDemo AgentServerDemo HttpToolDemo \
         CdpBrowserToolDemo; do
  java -cp target/cordis-java.jar cordis.demo.$d > /dev/null 2>&1 && echo "$d ok" || echo "$d FAILED"
done
```

| Demo | 验证内容 |
|---|---|
| `LifecycleDemo` | 14 步装配全过程：依赖驱动挂载、撤销服务后的级联卸载、重新装配自动恢复 |
| `TenantDemo` | `isolate` 分支隔离、同名服务互不可见、分支卸载不污染其他租户 |
| `SqliteDemo` | 依赖顺序无关、两段式异步初始化、建表与参数化查询、事件监听器 offload 查询、卸载重装恢复 |
| `HttpDemo` | OkHttp 并发（10×200ms 总耗时接近单次）、依赖驱动热插拔、连接失败路径 |
| `SseDemo` | SSE 逐事件、主循环零阻塞、主动取消、错误路径 |
| `AgentDemo` | 脚本 LLM 打通 loop、工具热插拔、取消、流式分片聚合 |
| `MemoryDemo` | 对话落库、业务插件重装后历史仍在、`tool_calls` 往返无损 |
| `AgentHardeningDemo` | 工具异常回填合法 JSON、轮次事务、残缺配对自修复 |
| `FsAgentDemo` | 沙箱/审批/大小上限 + 真实模型读写修改（缺 Key 自动跳过真实模型段） |
| `SkillAgentDemo` | 扫描、清单、窗口续读 + 真实模型加载技能（缺 Key 自动跳过真实模型段） |
| `ShellDemo` | 命令执行底线 32 条断言：argv 不经 shell、禁内联、沙箱、环境清洗、超时杀树、输出截断 |
| `AgentServerDemo` | 38 条端到端断言：`/health`、流式 `delta`、上下文压缩 5 态、记忆库隔离与防护 5 态、HTTP 6 态、三会话并发隔离、纯 CDP 浏览器 4 态、命令执行 5 态、人审 7 态 |
| `HttpToolDemo` | 13 条断言：白名单、`*` 全开、重定向逐跳、截断、二进制、POST 回显、热插拔 |
| `CdpBrowserToolDemo` | 17 条断言：纯 CDP open/ref 解析、type+click、真实 keydown、等待、弹窗自动处理、导航、截图、`file://` 与白名单拒绝、多页隔离 |
| `OpenAiAgentDemo` | 真实模型（需 `CORDIS_JAVA_API_KEY`）：多步 loop、流式与非流式结果一致性校验 |

---

## 已知限制与依赖选型

### 已知限制

- **未移植 `symbols.intercept`**：本范例无消费方，不提供表面生效、实际无消费方的 API。
- **skill 变更需重装插件**：未实现文件监听，重扫依靠 fiber reload。
- **浏览器反爬与 CDP 边界**：反爬页面（如百度验证码）为客观限制；CDP 引擎仅支持 Chromium 内核、不做自动等待重试、跨进程 iframe（OOPIF）取不到。

### 依赖与版本选择

| 依赖 | 版本 | 选型依据 |
|---|---|---|
| JDK | 8 | 目标基线；`maven.compiler.source/target = 1.8` |
| `sqlite-jdbc` | 3.47.2.0 | 保持 Java 8 字节码基线，内置 macOS/Linux/Windows（arm64 与 x86_64）本地库 |
| `okhttp` | 3.14.9 | 4.x 起改用 Kotlin 并引入 `kotlin-stdlib`；用于异步 HTTP、CDP WebSocket 与同步客户端 |
| `jackson-databind` | 2.17.2 | 仅用于 wire / 适配 / 应用 / CDP 协议解析，`cordis.core` 与顶层 `cordis.agent` 不依赖它 |
| `slf4j-api` / `slf4j-simple` | 2.0.17 | 日志门面（Java 8 基线），`slf4j-simple` 为 `runtime` 便捷实现，嵌入时可替换 |
| `marked` | 18.0.5（vendored） | 网页控制台 Markdown 渲染（42 KB 单文件，离线供出，不走 CDN） |
| `junit` | 4.13.2（`test` scope） | 核心模块单元测试（配合 `maven-surefire-plugin` 3.2.5），不进入发布 jar |
