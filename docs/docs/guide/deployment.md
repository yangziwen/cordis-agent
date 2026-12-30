# 部署与分发指南

本页覆盖三种交付形态：**源码构建（Maven JAR）**、**Docker 镜像** 与 **免安装绿色包（内置裁剪 Java 运行时）**。全项目纯 Java 依赖，不依赖 Node.js。

---

## 1. 环境与源码构建

- **JDK 8+**（`maven.compiler.source/target = 1.8`，全部代码可在 JDK 8 编译）
- **Maven 3.6+**

```bash
mvn package -DskipTests
# → target/cordis-java.jar           （约 17 MB，可执行胖包；文件名不含版本，升级不用改命令）
# → target/cordis-java-<version>.jar （瘦 jar，仅供其他工程作为 Maven 依赖引用）
#   mvn install / deploy 时胖包以 classifier=fat 上传：cordis-java-<version>-fat.jar
```

> 依赖已存在于本地仓库时，可追加 `-o` 使用离线解析缩短构建时间。

### 本地直接启动

```bash
export CORDIS_JAVA_API_KEY=<你的 API Key>               # 必填（作为 Bearer Token 发送）
export CORDIS_JAVA_BASE_URL=https://api.deepseek.com    # 可选，默认 https://api.deepseek.com
export CORDIS_JAVA_MODEL=deepseek-flash                 # 可选，默认 deepseek-flash
export CORDIS_JAVA_MAX_TOKENS=8192                      # 可选，单次输出上限；不设则由网关决定

# 启动服务（原生支持当前目录 cordis.config 与 --config / --no-config）
java -jar target/cordis-java.jar server --port 8787 --root ~/agent-ws --enable-http --allow-host '*'

# 启用纯 CDP 无头浏览器（直连本机 Chrome/Chromium/Edge，无需 node）：白名单复用 --allow-host
java -jar target/cordis-java.jar server --port 8787 --root ~/agent-ws --allow-host '*' --enable-cdp

# 另开终端启动命令行客户端（或直接打开 http://127.0.0.1:8787/ 网页控制台）
java -jar target/cordis-java.jar cli
```

- `--allow-host '*'` 仅建议本地调试，**引号不能省**（防止被 shell 当通配符展开）；生产应限定为具体域名如 `--allow-host '*.corp.com'`。
- 常用参数可直接写进 `cordis.config`，启动 banner 会打印实际加载的配置文件路径，详见 [服务、接口与客户端参考](server-and-cli.md#把参数放进-cordisconfig)。

---

## 2. Docker 镜像（纯 CDP，不带 node）

仓库根目录的 `Dockerfile` 基于 `eclipse-temurin:8-jre-jammy` + fat jar，浏览器走 `--enable-cdp`（纯 CDP 引擎），按「是否内置 Chrome」拆成两个 target：

| target / tag | 是否内置 Chrome | 用途 | 预估体积（压缩后 / 未压缩） |
| --- | --- | --- | --- |
| `cdp-bundled`（默认）→ `cordis-java:cdp-bundled` | 是（Chrome stable deb） | 单容器开箱即用 | 280–310 MB / ~850 MB |
| `cdp-remote` → `cordis-java:cdp-remote` | 否 | 连外部/远程浏览器，主镜像轻 | 110–130 MB / ~320 MB |

```bash
# 内置 Chrome（默认 target）
docker build -t cordis-java:cdp-bundled .

# 不内置 Chrome（连外部 CDP）
docker build --target cdp-remote -t cordis-java:cdp-remote .

# 无额外参数时，Dockerfile 默认内置开发/演示参数：
#   server --port 8787 --root /data --bind 0.0.0.0 --enable-cdp
#          --allow-host '*' --enable-http --model deepseek-flash
#          --exec-approve --allow-exec python3 --allow-write
# 注意：该默认参数放行了全域名/HTTP/写入/python3（需人审）并指定了 --model deepseek-flash
docker run --rm -p 8787:8787 \
  -e CORDIS_JAVA_API_KEY=<api-key> -e CORDIS_JAVA_BASE_URL=https://api.deepseek.com \
  -v "$PWD/agent-ws:/data" cordis-java:cdp-bundled

# 生产或收紧权限/更换模型时，在镜像名后完整追加参数（会覆盖默认参数分支）
docker run --rm -p 8787:8787 -e CORDIS_JAVA_API_KEY=... -e CORDIS_JAVA_BASE_URL=... \
  -v "$PWD/agent-ws:/data" cordis-java:cdp-bundled \
    server --port 8787 --root /data --bind 0.0.0.0 --enable-cdp --allow-host '*.example.com' --enable-http

# 外置浏览器版：无额外参数时自动追加 --cdp-remote ${CORDIS_JAVA_CDP_REMOTE:-http://browser:9222}
docker run --rm -p 8787:8787 --network cordis \
  -e CORDIS_JAVA_API_KEY=... -e CORDIS_JAVA_BASE_URL=... \
  -e CORDIS_JAVA_CDP_REMOTE=http://browser:9222 \
  -v "$PWD/agent-ws:/data" cordis-java:cdp-remote
```

### 容器注意事项

- **用户权限**：进程以非 root（uid 10001 `cordis`）运行，挂载目录需该 uid 可写或加 `-u "$(id -u):$(id -g)"`。
- **记忆库持久化**：会话记忆默认落在容器内的 `/home/cordis/.cordis/workspaces/...`，使用 `--rm` 重建容器如需保留历史，可额外挂载 `-v "$PWD/cordis-state:/home/cordis/.cordis"` 或显式传入 `--memory /data/.cordis/memory.db`。
- **中文字体**：中文页面截图需把 `cdp-bundled` 里的 `fonts-liberation` 换成 `fonts-noto-cjk`（体积 +~100 MB）。
- **网络与安全**：控制台无鉴权，`--bind 0.0.0.0` 只适合本机或可信内网映射端口；`.dockerignore` 已把 `target/`、`docs/`、`skills/`、`agent-workspace/` 等排除在构建上下文外。
- **外置浏览器**：用 `cdp-remote` 或在宿主机/另一个容器跑 Chrome（跨容器需 `--remote-debugging-address=0.0.0.0 --remote-debugging-port=9222 --no-sandbox --disable-dev-shm-usage`），Agent 侧加 `--cdp-remote http://browser:9222`；关服务只断连接，不杀对端浏览器。CDP 端口等于浏览器完全控制权，只应放在内部网络 / localhost。

---

## 3. 免安装绿色包（内置最小 Java 运行时）

如需分发给未安装 Java 环境的机器，可用 `scripts/build-dist.sh` 通过 JDK 17+ 的 `jlink` 裁剪出最小运行时（不含 `java.desktop` 等冗余模块），与 `cordis-java.jar` 和统一入口 `bin/cordis` / `bin/cordis.bat` 打成一个目录及归档包：

```bash
# 查看各目标平台在本机的就绪状态
./scripts/build-dist.sh --list-targets

# 按目标平台打包（不传 --target 默认当前本机平台；无需切换默认 Java 8）
./scripts/build-dist.sh --target mac-arm       # macOS Apple Silicon → .tar.gz（bin/cordis）
./scripts/build-dist.sh --target mac-intel     # macOS Intel        → .tar.gz（bin/cordis）
./scripts/build-dist.sh --target windows       # Windows x64        → .zip（bin/cordis.bat）
./scripts/build-dist.sh --target linux-x64     # Linux x64          → .tar.gz（bin/cordis）

# 离线构建或跳过编译直接裁剪：
./scripts/build-dist.sh --target mac-intel --skip-build
./scripts/build-dist.sh --target windows --skip-build --target-jdk ~/.cordis/jdks/windows-x64
```

产物位于 `dist/cordis-java-<version>-<os>-<arch>/` 与同名压缩包（macOS/Linux 为 `.tar.gz`，Windows 为 `.zip`）。拷到目标机器后解压即可启动（目标机无需安装 Java 或 Node.js）：

```bash
# macOS / Linux
tar -xzf cordis-java-<version>-<os>-<arch>.tar.gz
cd cordis-java-<version>-<os>-<arch>

# 1. 设置凭证（CORDIS_JAVA_API_KEY 必填；base-url 与 model 已有默认值，按需覆盖）
export CORDIS_JAVA_API_KEY=<你的 API Key>
# export CORDIS_JAVA_BASE_URL=https://api.deepseek.com   # 可选，默认值
# export CORDIS_JAVA_MODEL=deepseek-flash                # 可选，默认值

# 2. 启动：方式 A（推荐）—— 弹出无地址栏独立桌面窗口（自动探测 8000-9000 可用端口，退出窗口自动停服）
./bin/cordis app --root ~/agent-ws --enable-cdp --allow-host '*'

#    方式 B —— 仅启动后台服务（未指定 --port 时自动探测 8000-9000 可用端口，实际地址见控制台输出）
./bin/cordis server --root ~/agent-ws --enable-cdp --allow-host '*'

# 也可以把常用参数写进同目录 cordis.config，之后一句启动：
cp cordis.config.example cordis.config   # 按需修改
./bin/cordis app                         # 或 ./bin/cordis server；支持 --config <file> / --no-config；命令行优先

# 3. 另开终端启动命令行客户端，或查看版本/帮助信息
./bin/cordis cli
./bin/cordis app --help
./bin/cordis --version
```

Windows 解压 `.zip` 后使用 PowerShell 启动：

```powershell
$env:CORDIS_JAVA_API_KEY = "<你的 API Key>"
# 独立桌面窗口（自动调本机 Edge/Chrome --app 模式，关窗自动停服）：
.\bin\cordis.bat app --enable-cdp --allow-host '*' --allow-write --enable-http
# 或仅启动后台服务：
.\bin\cordis.bat server --enable-cdp --allow-host '*' --allow-write --enable-http
# 将 cordis.config.example 复制为 cordis.config 后可直接 .\bin\cordis.bat app
```

- **自动端口探测**：通过 `bin/cordis`、`bin/cordis.bat` 或双击 `Cordis.app` 启动且未显式传入 `--port` 时（或 `cordis.config` 中配置的端口已被占用时），启动脚本自动在本地 **8000–9000** 范围内探测首个可用端口并透传 `--port` 给 `AgentServer`，多实例并行启动不会冲突。
- **独立桌面窗选项（`cordis app`）**：支持所有 `server` 参数与 `cordis.config`：
  - **macOS**：打包时自动编译极简原生 `Cordis.app`（约 100 KB，基于系统内置 `WKWebView` + 自定义 Cordis Dock 图标，无需 Chrome，点左上角红 `×` 立即同步停服）；访达直接双击 `Cordis.app` 时自动探测 8000–9000 空闲端口，不读取 `~/.zshrc` 等落盘脚本（如需免弹窗启动，可用 `launchctl setenv CORDIS_JAVA_API_KEY "<key>"` 注入到当前系统登录会话内存，否则打开窗口后在锁屏弹窗录入、仅存进程内存），并默认开启工作区写入（`--allow-write`）、HTTP（`--enable-http`）、CDP 浏览器（`--enable-cdp`）、全量域名（`--allow-host '*'`）及 `python3`/`python` 执行（带网页审批 `--exec-approve`），且自动补齐常见 Homebrew / pyenv / conda `PATH`（同目录 `cordis.config` 中显式配置的项会优先生效）；如想强制改用 Chrome `--app` 模式，可设 `CORDIS_APP_BROWSER`；
  - **Windows / Linux**：自动探测本机 Edge / Chrome / Chromium 以 `--app` 无地址栏模式启动（会话持久化在 `~/.cordis/app-profile`），未检测到时降级用系统默认浏览器打开；
  - 可用环境变量：`CORDIS_APP_BROWSER`（指定浏览器）、`CORDIS_APP_SIZE`（默认 `1280,820`）、`CORDIS_APP_PROFILE`（仅 Chrome/Edge 模式）。
- **全局命令**：macOS / Linux 支持软链调用，如 `ln -s "$(pwd)/bin/cordis" /usr/local/bin/cordis`，之后在任意目录直接执行 `cordis app` / `cordis server` / `cordis cli`。
- **与直接 `java -jar` 的区别**：`bin/cordis` / `bin/cordis.bat` 始终使用随包附带的 `runtime/bin/java`，并通过 `-Dcordis.home` 让 `AgentServer` 优先读取安装包根目录的 `cordis.config`，无需目标机器装 Java 或 node；`--enable-cdp` 直接复用本机 Chrome / Chromium / Edge 或连接 `--cdp-remote`。
- **跨平台环境准备**：在 macOS 上打 `mac-intel` 可直接复用本机 x86_64 Mac JDK（SDKMAN 将 `~/.sdkman/etc/config` 中的 `sdkman_rosetta2_compatible=true` 后可拉取）；打 `windows` / `linux` 需准备一份与本机 `jlink` 同版本的目标平台 JDK（含 `jmods/`）放到 `~/.cordis/jdks/<target>` 或经 `--target-jdk` 传入——若本机缺少对应环境，直接运行 `--target <平台>` 脚本会自动打印可复制的下载与准备命令。
