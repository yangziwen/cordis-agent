<div align="center">
    <img src="https://yangziwen.github.io/cordis-java/logo.png" alt="Cordis-Java" width="240" style="margin: 0 auto">
</div>

# Cordis-Java

[Cordis](https://github.com/cordiverse/cordis) 插件架构的 Java 8 实现，并在此基础上构建了一套纯 Java、零 Node.js 依赖的可运行 AI Agent 基础设施：文件系统沙箱、SQLite 持久化、HTTP / SSE、Skill、纯 CDP 无头浏览器、受控命令执行、多轮工具调用循环，以及开箱即用的 `AgentServer`（HTTP / SSE / Web 控制台）与 `AgentCli`。

📘 **原理教程**：[从 0 构建一个 Agent（13 章）](https://yangziwen.github.io/cordis-java/course/)（本地源码：[docs/docs/course/README.md](docs/docs/course/README.md)）
📖 **使用与参考手册**：[部署与分发](docs/docs/guide/deployment.md) · [服务、接口与客户端参考](docs/docs/guide/server-and-cli.md) · [架构速查、安全与验证清单](docs/docs/guide/architecture-and-testing.md)

<img width="2474" height="1768" alt="Cordis-Java 网页控制台" src="https://github.com/user-attachments/assets/29173977-b420-4573-b49f-719e30b24abf" />

---

## 核心特性

| 维度 | 要点 |
|---|---|
| **插件内核（`cordis.core`）** | 依赖注入（`Component` → 6 态 `Fiber` → `Registry`）、单线程主循环 + 阻塞池无锁调度、一等 `Promise` / `Deferred`、5 种事件派发、`ctx.isolate` 多租户隔离 |
| **安全可控的能力层** | 词法 + 符号链接双校验文件沙箱、写前审批、重定向逐跳白名单 HTTP、OkHttp WebSocket 直连纯 CDP 浏览器（无障碍树 `[ref=eN]`，支持本地/远程 Chrome）、argv 不经 shell 的受控脚本执行与人审队列 |
| **编排与记忆** | 多轮并发工具调用、`maxSteps` 强制收尾、逐 token 流式 SSE、SQLite 持久化（默认按工作区外部隔离在 `~/.cordis/workspaces/...` + 防误删保护）、`qa` 主干与过程分离、长会话滚动 AI 上下文压缩 |
| **轻量化交付** | 纯 Java 8 基线、无 Node.js 依赖；提供 Fat JAR、同源零构建 Web 控制台、交互式 CLI、Docker 双镜像（内置 / 外置 Chrome）与多平台 `jlink` 免安装绿色包 |

---

## 快速开始

### 1. 源码构建并启动（JDK 8+ / Maven 3.6+）

```bash
# 构建可执行胖包 target/cordis-java.jar（约 17 MB，纯 Java 依赖）
mvn package -DskipTests

# 凭证仅从环境变量读取（OpenAI 兼容，默认网关 https://api.deepseek.com / 模型 deepseek-flash）
export CORDIS_JAVA_APP_ID=<你的 API Key>

# 启动服务（默认只读、不出网、不启用浏览器、不执行命令；按需显式放开）
./scripts/run-agent.sh server --port 8787 --root ~/agent-ws --enable-http --enable-cdp --allow-host '*'
```

启动后直接打开浏览器访问 **`http://127.0.0.1:8787/`** 使用网页控制台，或在另一终端运行命令行客户端：

```bash
./scripts/run-agent.sh cli
```

> 常用启动参数可写入 `cordis.config`（支持 `--config` / `--no-config`，命令行优先）；记忆库默认脱离工作区隔离存放，也可用 `--memory <file>` 自定义。全部 25 个 CLI 参数与接口详情见 [服务、接口与客户端参考](docs/docs/guide/server-and-cli.md)。

### 2. Docker 一键运行（内置 / 外置 Chrome）

```bash
# 内置 Chrome（默认 target，开箱即用；不内置 Chrome 可加 --target cdp-remote）
docker build -t cordis-java:cdp-bundled .

docker run --rm -p 8787:8787 \
  -e CORDIS_JAVA_APP_ID=<api-key> \
  -v "$PWD/agent-ws:/data" \
  -v "$PWD/cordis-state:/home/cordis/.cordis" \
  cordis-java:cdp-bundled
```

### 3. 免安装绿色包（目标机无需装 Java）

```bash
./scripts/build-dist.sh --list-targets         # 查看各平台 JDK 就绪状态
./scripts/build-dist.sh --target mac-arm       # 支持 mac-arm / mac-intel / windows / linux-x64
# 解压后直接运行：./bin/cordis server（Windows 为 .\bin\cordis.bat server）
```

> Docker 参数覆盖、外置浏览器连 `cdp-remote` 以及跨平台绿色包环境准备，详见 [部署与分发指南](docs/docs/guide/deployment.md)。

---

## 架构总览

依赖方向严格向下，能力层不感知 Agent，wire 协议不进入内核与顶层 `cordis.agent`：

```mermaid
graph TD
  App["cordis.app<br/>Launcher · AgentServer · AgentCli · WorkspaceInitializer"]
  Adapter["cordis.agent.*（适配层与套装）<br/>fs / http / cdp / skill / shell 工具 · kit · llm wire"]
  Agent["cordis.agent（编排层）<br/>loop · ToolService · MemoryService · SessionService · ContextCompactor"]
  Cap["cordis.sqlite · http · fs · skill · shell · browser.cdp（能力层）<br/>只提供能力，不认识 agent，不返回给模型看的 JSON"]
  Core["cordis.core（内核）<br/>Context · Fiber · Registry · Scheduler · Promise · Events"]

  App --> Adapter
  App --> Agent
  Adapter --> Agent
  Adapter --> Cap
  Agent --> Cap
  Agent --> Core
  Cap --> Core
```

```
src/main/java/cordis/
  core/        ← 内核：Context · Fiber · Registry · Scheduler · Promise · EventsService
  sqlite/      ← SQLite 异步两段式初始化与事务
  http/        ← OkHttp 异步 HTTP + SSE 解析 + 白名单策略
  fs/          ← 文件系统沙箱（词法 + 符号链接）与写前审批
  skill/       ← 技能目录扫描（清单常驻 + 正文窗口续读）
  browser/     ← PageSnapshot；browser/cdp/ ← 纯 CDP 浏览器引擎（本地 / 远程）
  shell/       ← 受控命令执行（argv 不经 shell、禁内联、杀进程树、人审板）
  agent/       ← loop、工具表、记忆、会话、上下文压缩
  agent/*/     ← 工具适配层（fs / http / skill / shell / browser.cdp）· kit · llm wire
  app/         ← Launcher · AgentServer · AgentCli
  demo/        ← 15 个端到端回归与教学 demo
```

---

## 文档导航

| 文档 | 适合谁看 | 内容 |
|---|---|---|
| [从 0 构建一个 Agent（13 章教程）](docs/docs/course/README.md) | 想吃透原理 / 自己写 Agent | 从模型调用、内核、线程模型、工具契约、Loop、记忆、预算、安全到服务化，每章附「最小验证」与「代价」 |
| [部署与分发指南](docs/docs/guide/deployment.md) | 打包 / 上线 / 跨平台分发 | Maven 胖瘦包、Docker 双 target（`cdp-bundled` / `cdp-remote`）、多平台 `jlink` 免安装绿色包 |
| [服务、接口与客户端参考](docs/docs/guide/server-and-cli.md) | 日常使用 / 集成调用 | 25 个 CLI 参数、`cordis.config`、记忆与压缩、HTTP/SSE 全接口、AgentCli、Web 控制台、Java 库嵌入示例 |
| [架构速查、安全与验证清单](docs/docs/guide/architecture-and-testing.md) | 维护代码 / 安全审计 | 包结构与工具清单、线程与日志规范、安全关口表、12 个单测类 + 15 个 Demo 清单、已知限制与依赖选型 |

---

## 验证

```bash
# 核心模块单元测试（12 个测试类、38 条用例，纯离线秒级跑完）
mvn test

# 端到端服务回归（38 条断言，含流式、并发、压缩、记忆库防护、纯 CDP、人审）
java -cp target/cordis-java.jar cordis.demo.AgentServerDemo
```

完整单测列表与 15 个 Demo 批量回归脚本见 [架构速查、安全与验证清单](docs/docs/guide/architecture-and-testing.md#验证与回归)。

---

## License

Apache License 2.0（见 [pom.xml](pom.xml)）
