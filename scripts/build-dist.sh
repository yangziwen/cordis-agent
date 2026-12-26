#!/usr/bin/env bash
#
# 构建 cordis-java 免安装绿色分发包（内置 jlink 裁剪的最小 Java 运行时，
# 目标机器无需安装 Java 环境，解压即用）。
#
# 产物：
#   dist/cordis-java-<version>-<os>-<arch>/
#     ├── bin/cordis              ← 统一启动入口（server / cli），强制走自带 runtime
#     ├── lib/cordis-java.jar     ← 可执行 fat jar
#     ├── runtime/                ← jlink 裁剪的最小 JRE（不含 java.desktop 等冗余模块）
#     ├── cordis.config.example   ← 配置示例（复制为 cordis.config 生效）
#     └── README-DIST.txt         ← 使用说明
#   dist/cordis-java-<version>-<os>-<arch>.tar.gz
#
# 说明：
#   - 源码仍按 pom.xml 的 Java 8 基线编译，但裁剪 runtime 需要 JDK 17+（含 jlink）。
#   - 脚本会自动探测本机 JDK 17+（优先 JLINK_JAVA_HOME / --jdk，其次 SDKMAN 开源构建），
#     无需手动切换默认 Java 版本。
#   - 浏览器推荐走 --enable-cdp（复用本机 Chrome，零 node / Playwright 依赖）；
#     只有在显式传 --enable-browser 时，bin/cordis 才会探测 node。
#
# 用法：
#   ./scripts/build-dist.sh                      # 编译打包并产出目录 + tar.gz
#   ./scripts/build-dist.sh --skip-build         # 复用已有 target/cordis-java.jar
#   ./scripts/build-dist.sh --offline            # Maven 加 -o 离线构建
#   ./scripts/build-dist.sh --jdk /path/to/jdk   # 显式指定用于 jlink 的 JDK 17+
#   ./scripts/build-dist.sh --out dist           # 指定输出根目录（默认 dist）
#   ./scripts/build-dist.sh --no-archive         # 只生成目录，不打 tar.gz
#   ./scripts/build-dist.sh --extra-modules m1,m2
#
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
REPO_ROOT=$(cd "$SCRIPT_DIR/.." && pwd)

OUT_DIR="$REPO_ROOT/dist"
SKIP_BUILD=0
MVN_OFFLINE=0
NO_ARCHIVE=0
JLINK_JDK=${JLINK_JAVA_HOME:-}
EXTRA_MODULES=""

# 最小必需模块（经 jdeps 验证 + 补齐动态/加密/信号模块；故意排除 Jackson 可选反射引用的 java.desktop）：
#   java.base        — 核心运行时
#   java.logging     — java.sql / 驱动日志基础
#   java.sql         — SQLite JDBC（sqlite-jdbc）
#   jdk.httpserver   — AgentServer（com.sun.net.httpserver.HttpServer）
#   jdk.crypto.ec    — OkHttp 访问 https:// 模型网关必需（jdeps 静态扫不出来）
#   jdk.unsupported  — AgentCli 接管 SIGINT（sun.misc.Signal）
#   jdk.charsets     — 完整字符集支持（GBK / GB18030 等中文页面与脚本输出）
#   jdk.zipfs        — jar:// FileSystemProvider（Playwright 从 fat jar 释放驱动脚本必需）
BASE_MODULES="java.base,java.logging,java.sql,jdk.httpserver,jdk.crypto.ec,jdk.unsupported,jdk.charsets,jdk.zipfs"

usage() {
    sed -n '2,32p' "$0" | sed 's/^# \{0,1\}//'
}

note() {
    printf '[build-dist] %s\n' "$*" >&2
}

fail() {
    printf '[build-dist] 错误：%s\n' "$*" >&2
    exit 1
}

while [ $# -gt 0 ]; do
    case "$1" in
        --skip-build)
            SKIP_BUILD=1
            shift
            ;;
        --offline|-o)
            MVN_OFFLINE=1
            shift
            ;;
        --no-archive)
            NO_ARCHIVE=1
            shift
            ;;
        --jdk)
            [ $# -ge 2 ] || fail "--jdk 需要指定 JDK 根目录"
            JLINK_JDK=$2
            shift 2
            ;;
        --out)
            [ $# -ge 2 ] || fail "--out 需要指定输出目录"
            OUT_DIR=$2
            shift 2
            ;;
        --extra-modules)
            [ $# -ge 2 ] || fail "--extra-modules 需要指定逗号分隔的模块名"
            EXTRA_MODULES=$2
            shift 2
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            fail "未知参数：$1（用 --help 查看用法）"
            ;;
    esac
done

# ---------- 1. 解析版本与平台 ----------

detect_version() {
    # 从 pom.xml 读取 <project> 下的第一个 <version>（不依赖 mvn help:evaluate）
    awk '
        /<parent>/ { in_parent=1 }
        /<\/parent>/ { in_parent=0; next }
        !in_parent && /<version>/ {
            gsub(/.*<version>|<\/version>.*/, "")
            gsub(/^[[:space:]]+|[[:space:]]+$/, "")
            print
            exit
        }
    ' "$REPO_ROOT/pom.xml"
}

detect_os() {
    case "$(uname -s)" in
        Darwin) echo macos ;;
        Linux)  echo linux ;;
        MINGW*|MSYS*|CYGWIN*) echo windows ;;
        *) uname -s | tr '[:upper:]' '[:lower:]' ;;
    esac
}

detect_jdk_arch() {
    local java_bin="$1/bin/java"
    local raw
    raw=$("$java_bin" -XshowSettings:properties -version 2>&1 | awk -F= '/os\.arch =/ { gsub(/^[[:space:]]+|[[:space:]]+$/, "", $2); print $2; exit }')
    case "${raw:-$(uname -m)}" in
        arm64|aarch64) echo arm64 ;;
        x86_64|amd64)  echo x64 ;;
        *) echo "${raw:-$(uname -m)}" ;;
    esac
}

VERSION=$(detect_version)
[ -n "$VERSION" ] || fail "无法从 pom.xml 解析版本号"
OS=$(detect_os)

# ---------- 2. 探测用于 jlink 的 JDK 17+ ----------

jdk_major() {
    local java_bin="$1/bin/java"
    [ -x "$java_bin" ] || return 1
    local ver
    ver=$("$java_bin" -version 2>&1 | head -1 | sed -E 's/.*"([0-9]+).*/\1/')
    case "$ver" in
        ''|*[!0-9]*) return 1 ;;
    esac
    echo "$ver"
}

usable_jlink_jdk() {
    local home=${1:-}
    [ -n "$home" ] && [ -x "$home/bin/java" ] && [ -x "$home/bin/jlink" ] || return 1
    local major
    major=$(jdk_major "$home") || return 1
    [ "$major" -ge 17 ]
}

pick_jlink_jdk() {
    # 1) 显式指定（--jdk 或 JLINK_JAVA_HOME）
    if [ -n "$JLINK_JDK" ]; then
        usable_jlink_jdk "$JLINK_JDK" || fail "指定的 JDK 不可用或版本低于 17：$JLINK_JDK"
        printf '%s\n' "$JLINK_JDK"
        return 0
    fi

    # 2) 当前 JAVA_HOME（若本身就是 JDK 17+）
    if usable_jlink_jdk "${JAVA_HOME:-}"; then
        printf '%s\n' "$JAVA_HOME"
        return 0
    fi

    # 3) SDKMAN：优先开源发行版（*-open / *-tem / *-amzn / *-zulu / *-librca / *-graalce），
    #    按常见稳定版本顺序挑（21 → 17 → 24 → 22 → 25 → 其他），最后兜底商业构建（如 *-graal）
    local sdk_root="${SDKMAN_DIR:-$HOME/.sdkman}/candidates/java"
    if [ -d "$sdk_root" ]; then
        local pattern candidate
        for pattern in \
            "$sdk_root"/21*-open "$sdk_root"/21*-tem "$sdk_root"/21*-amzn "$sdk_root"/21*-zulu "$sdk_root"/21*-librca "$sdk_root"/21*-graalce \
            "$sdk_root"/17*-open "$sdk_root"/17*-tem "$sdk_root"/17*-amzn "$sdk_root"/17*-zulu "$sdk_root"/17*-librca "$sdk_root"/17*-graalce \
            "$sdk_root"/24*-open "$sdk_root"/24*-tem "$sdk_root"/24*-graalce \
            "$sdk_root"/22*-open "$sdk_root"/22*-tem "$sdk_root"/22*-graalce \
            "$sdk_root"/25*-open "$sdk_root"/25*-tem "$sdk_root"/25*-graalce \
            "$sdk_root"/*-open "$sdk_root"/*-tem "$sdk_root"/*-graalce \
            "$sdk_root"/*
        do
            for candidate in $pattern; do
                [ -d "$candidate" ] || continue
                [ "$(basename "$candidate")" = "current" ] && continue
                if usable_jlink_jdk "$candidate"; then
                    printf '%s\n' "$candidate"
                    return 0
                fi
            done
        done
    fi

    # 4) macOS 系统 JDK 注册表
    if [ "$OS" = "macos" ] && [ -x /usr/libexec/java_home ]; then
        local mac_jdk
        for v in 21 17 24 22 25; do
            mac_jdk=$(/usr/libexec/java_home -v "$v" 2>/dev/null || true)
            if usable_jlink_jdk "$mac_jdk"; then
                printf '%s\n' "$mac_jdk"
                return 0
            fi
        done
    fi

    fail "未找到可用的 JDK 17+（需要 jlink）。请安装 JDK 17/21/24 后用 --jdk <路径> 或 JLINK_JAVA_HOME 指定"
}

SELECTED_JDK=$(pick_jlink_jdk)
JDK_MAJOR=$(jdk_major "$SELECTED_JDK")
ARCH=$(detect_jdk_arch "$SELECTED_JDK")
note "使用 JDK $JDK_MAJOR ($ARCH) 裁剪运行时：$SELECTED_JDK"

# ---------- 3. 构建 fat jar ----------

JAR_PATH="$REPO_ROOT/target/cordis-java.jar"
if [ "$SKIP_BUILD" -eq 0 ]; then
    note "执行 Maven 打包（target/cordis-java.jar）..."
    MVN_ARGS=(-q -DskipTests package)
    if [ "$MVN_OFFLINE" -eq 1 ]; then
        MVN_ARGS=(-o "${MVN_ARGS[@]}")
    fi
    (cd "$REPO_ROOT" && mvn "${MVN_ARGS[@]}")
fi
[ -f "$JAR_PATH" ] || fail "找不到 $JAR_PATH（去掉 --skip-build 或先执行 mvn package -DskipTests）"

# ---------- 4. 组装绿色包目录 ----------

BUNDLE_NAME="cordis-java-${VERSION}-${OS}-${ARCH}"
BUNDLE_DIR="$OUT_DIR/$BUNDLE_NAME"
ARCHIVE_PATH="$OUT_DIR/${BUNDLE_NAME}.tar.gz"

mkdir -p "$OUT_DIR"
rm -rf "$BUNDLE_DIR"
mkdir -p "$BUNDLE_DIR/bin" "$BUNDLE_DIR/lib"

cp "$JAR_PATH" "$BUNDLE_DIR/lib/cordis-java.jar"

MODULES="$BASE_MODULES"
if [ -n "$EXTRA_MODULES" ]; then
    MODULES="${MODULES},${EXTRA_MODULES}"
fi

# JDK 21+ 推荐 --compress=zip-6（--compress=2 在 21+ 已被弃用并在新版本报警告）
if [ "$JDK_MAJOR" -ge 21 ]; then
    COMPRESS_FLAG="--compress=zip-6"
else
    COMPRESS_FLAG="--compress=2"
fi

note "裁剪最小 runtime（模块：$MODULES）..."
"$SELECTED_JDK/bin/jlink" \
    --add-modules "$MODULES" \
    --strip-debug \
    --no-man-pages \
    --no-header-files \
    "$COMPRESS_FLAG" \
    --output "$BUNDLE_DIR/runtime"

# ---------- 5. 生成绿色包统一入口 bin/cordis ----------

cat > "$BUNDLE_DIR/bin/cordis" <<'EOF'
#!/usr/bin/env bash
#
# cordis-java 免安装绿色包统一入口：始终使用随包附带的 runtime/bin/java，
# 不依赖目标机器是否安装 Java 环境。
#
# 用法：
#   cordis server [选项...]        # 启动 AgentServer（默认读取同级或当前目录 cordis.config）
#   cordis cli [地址] [选项...]    # 启动控制台客户端
#   cordis --version               # 查看版本与内置运行时信息
#
set -euo pipefail

# 解析软链接，支持将 bin/cordis 软链到 /usr/local/bin/cordis 或 ~/.local/bin/cordis
SOURCE="$0"
while [ -L "$SOURCE" ]; do
    DIR=$(cd -P "$(dirname "$SOURCE")" && pwd)
    SOURCE=$(readlink "$SOURCE")
    case "$SOURCE" in
        /*) ;;
        *)  SOURCE="$DIR/$SOURCE" ;;
    esac
done
BIN_DIR=$(cd -P "$(dirname "$SOURCE")" && pwd)
DIST_HOME=$(cd "$BIN_DIR/.." && pwd)

JAVA_BIN="$DIST_HOME/runtime/bin/java"
JAR="$DIST_HOME/lib/cordis-java.jar"
MIN_NODE_MAJOR=18

note() {
    printf '[cordis] %s\n' "$*" >&2
}

fail() {
    printf '[cordis] %s\n' "$*" >&2
    exit 1
}

[ -x "$JAVA_BIN" ] || fail "找不到内置 Java 运行时：$JAVA_BIN"
[ -f "$JAR" ] || fail "找不到核心包：$JAR"

if [ "${1:-}" = "--version" ] || [ "${1:-}" = "-v" ]; then
    printf 'cordis-java %s\n' "@@CORDIS_VERSION@@"
    "$JAVA_BIN" -version 2>&1 | sed 's/^/  /'
    exit 0
fi

trim() {
    printf '%s' "$1" | sed 's/^[[:space:]]*//; s/[[:space:]]*$//'
}

is_true() {
    case ${1:-} in
        1|true|TRUE|True|yes|YES|on|ON) return 0 ;;
        *) return 1 ;;
    esac
}

is_false() {
    case ${1:-} in
        0|false|FALSE|False|no|NO|off|OFF) return 0 ;;
        *) return 1 ;;
    esac
}

expand_home() {
    case $1 in
        "~") printf '%s\n' "$HOME" ;;
        "~/"*) printf '%s\n' "$HOME/${1:2}" ;;
        *) printf '%s\n' "$1" ;;
    esac
}

# ---------- 参数分拣：--config / --no-config 由脚本消费，其余原样传给 Java ----------

SUBCOMMAND=""
REST_ARGS=()
CONFIG_FILE=${CORDIS_CONFIG:-}
USE_CONFIG=1
NEED_VALUE=0
SEEN_SUBCOMMAND=0

for arg in ${1+"$@"}; do
    if [ "$NEED_VALUE" -eq 1 ]; then
        CONFIG_FILE=$arg
        NEED_VALUE=0
        continue
    fi
    case $arg in
        --config|-c) NEED_VALUE=1 ;;
        --config=*)  CONFIG_FILE=${arg#--config=} ;;
        --no-config) USE_CONFIG=0 ;;
        *)
            if [ "$SEEN_SUBCOMMAND" -eq 0 ]; then
                SUBCOMMAND=$arg
                SEEN_SUBCOMMAND=1
            else
                REST_ARGS+=("$arg")
            fi
            ;;
    esac
done
[ "$NEED_VALUE" -eq 0 ] || fail "--config 后面要给一个文件路径"

# ---------- 配置文件 → 命令行参数 ----------

CONFIG_ARGS=()
CONFIG_USED=""

load_config() {
    local file=$1
    local line key value items item number=0

    while IFS= read -r line || [ -n "$line" ]; do
        number=$((number + 1))
        line=${line%$'\r'}
        line=$(trim "$line")
        case $line in
            ""|\#*) continue ;;
        esac
        case $line in
            *=*) ;;
            *) note "配置第 $number 行不是 key=value，已跳过：$line"; continue ;;
        esac
        key=$(trim "${line%%=*}")
        value=$(trim "${line#*=}")
        case $key in
            port|bind|model|base-url|max-steps|max-tokens|exec-timeout)
                CONFIG_ARGS+=("--$key" "$value")
                ;;
            root|skills)
                CONFIG_ARGS+=("--$key" "$(expand_home "$value")")
                ;;
            browser-channel|cdp-chrome|cdp-remote)
                CONFIG_ARGS+=("--$key" "$value")
                ;;
            allow-host|allow-exec)
                items=${value//,/ }
                set -f
                for item in $items; do
                    CONFIG_ARGS+=("--$key" "$item")
                done
                set +f
                ;;
            allow-write|debug|enable-http|enable-browser|browser-headful|enable-cdp|cdp-headful|exec-approve)
                if is_true "$value"; then
                    CONFIG_ARGS+=("--$key")
                elif ! is_false "$value"; then
                    note "配置第 $number 行 $key 的值「$value」不是布尔量，已按 false 处理"
                fi
                ;;
            *)
                note "配置第 $number 行是未知配置项「$key」，已忽略"
                ;;
        esac
    done < "$file"
}

if [ "$SUBCOMMAND" = "server" ] && [ "$USE_CONFIG" -eq 1 ]; then
    if [ -z "$CONFIG_FILE" ]; then
        for candidate in "$DIST_HOME/cordis.config" "./cordis.config"; do
            if [ -f "$candidate" ]; then
                CONFIG_FILE=$candidate
                break
            fi
        done
    fi
    if [ -n "$CONFIG_FILE" ]; then
        [ -f "$CONFIG_FILE" ] || fail "配置文件不存在：$CONFIG_FILE"
        load_config "$CONFIG_FILE"
        CONFIG_USED=$CONFIG_FILE
    fi
elif [ -n "$CONFIG_FILE" ] && [ "$SUBCOMMAND" != "server" ]; then
    note "配置文件只作用于 server 子命令，本次（${SUBCOMMAND:-无子命令}）忽略 $CONFIG_FILE"
fi

RUN_ARGS=()
if [ -n "$SUBCOMMAND" ]; then
    RUN_ARGS+=("$SUBCOMMAND")
fi
if [ ${#CONFIG_ARGS[@]} -gt 0 ]; then
    for item in "${CONFIG_ARGS[@]}"; do
        RUN_ARGS+=("$item")
    done
fi
if [ ${#REST_ARGS[@]} -gt 0 ]; then
    for item in "${REST_ARGS[@]}"; do
        RUN_ARGS+=("$item")
    done
fi

# ---------- 仅在启用 Playwright（--enable-browser）时才探测 node ----------

NEED_NODE=0
for arg in ${RUN_ARGS[@]+"${RUN_ARGS[@]}"}; do
    if [ "$arg" = "--enable-browser" ]; then
        NEED_NODE=1
        break
    fi
done

node_major() {
    "$1" -v 2>/dev/null | sed 's/^v//' | cut -d. -f1
}

usable_node() {
    [ -n "${1:-}" ] && [ -x "$1" ] || return 1
    local major
    major=$(node_major "$1")
    [ -n "$major" ] && [ "$major" -ge "$MIN_NODE_MAJOR" ]
}

pick_node() {
    local candidate
    for candidate in "${PLAYWRIGHT_NODEJS_PATH:-}" \
                     "$DIST_HOME/lib/node" \
                     "$(command -v node 2>/dev/null || true)" \
                     /opt/homebrew/bin/node \
                     /usr/local/bin/node \
                     ${NVM_DIR:-$HOME/.nvm}/versions/node/*/bin/node
    do
        if usable_node "$candidate"; then
            printf '%s\n' "$candidate"
            return 0
        fi
    done
    return 1
}

# ---------- JVM 参数：JDK 24+ 自动放行 sqlite-jdbc JNI 访问，避免 stderr 告警 ----------

JVM_EXTRA=()
RUNTIME_MAJOR=$("$JAVA_BIN" -version 2>&1 | head -1 | sed -E 's/.*"([0-9]+).*/\1/')
case "$RUNTIME_MAJOR" in
    ''|*[!0-9]*) ;;
    *)
        if [ "$RUNTIME_MAJOR" -ge 24 ]; then
            JVM_EXTRA+=(--enable-native-access=ALL-UNNAMED)
        fi
        ;;
esac

if [ -n "$CONFIG_USED" ] && [ -n "${CORDIS_VERBOSE:-}" ]; then
    note "配置：$CONFIG_USED（${#CONFIG_ARGS[@]} 个参数，命令行优先）"
fi

if [ "$NEED_NODE" -eq 1 ]; then
    if NODE=$(pick_node); then
        export PLAYWRIGHT_NODEJS_PATH="$NODE"
        if [ -n "${CORDIS_VERBOSE:-}" ]; then
            note "node: $NODE（$(node_major "$NODE").x）"
        fi
    else
        BUNDLE=$(ls "$DIST_HOME"/lib/driver-bundle-*.jar 2>/dev/null | head -1 || true)
        if [ -n "$BUNDLE" ]; then
            note "未找到 node，退回 driver-bundle classpath 方式（首次解压约 9s）"
            exec "$JAVA_BIN" ${JVM_EXTRA[@]+"${JVM_EXTRA[@]}"} ${JAVA_OPTS:-} \
                -cp "$JAR:$BUNDLE" cordis.app.Launcher ${RUN_ARGS[@]+"${RUN_ARGS[@]}"}
        fi
        fail "启用 --enable-browser 需要 node >= $MIN_NODE_MAJOR；改用 --enable-cdp 可直接复用本机 Chrome 无需 node"
    fi
fi

exec "$JAVA_BIN" ${JVM_EXTRA[@]+"${JVM_EXTRA[@]}"} ${JAVA_OPTS:-} \
    -jar "$JAR" ${RUN_ARGS[@]+"${RUN_ARGS[@]}"}
EOF

# 写入版本号（用临时文件避免 macOS / GNU sed -i 差异）
sed "s/@@CORDIS_VERSION@@/${VERSION}/g" "$BUNDLE_DIR/bin/cordis" > "$BUNDLE_DIR/bin/cordis.tmp"
mv "$BUNDLE_DIR/bin/cordis.tmp" "$BUNDLE_DIR/bin/cordis"
chmod +x "$BUNDLE_DIR/bin/cordis"

# ---------- 6. 生成示例配置与免安装说明 ----------

cat > "$BUNDLE_DIR/cordis.config.example" <<'EOF'
# 复制本文件为同目录下的 cordis.config 即可被 `bin/cordis server` 自动读取。
# 命令行参数优先级高于本文件；临时忽略本文件可加 --no-config。

port = 8787
bind = 127.0.0.1
root = ~/agent-ws
model = deepseek-flash
# base-url = https://api.deepseek.com
# max-steps = 32
# max-tokens = 8192

# 网络与浏览器（推荐纯 CDP 引擎，直接复用本机 Chrome，无需安装 node）
# allow-host = *.example.com
# enable-http = true
# enable-cdp = true
# cdp-remote = http://127.0.0.1:9222

# 写入与命令执行（默认全部关闭）
# allow-write = true
# allow-exec = python3
# exec-timeout = 60000
# exec-approve = true

debug = false
EOF

cat > "$BUNDLE_DIR/README-DIST.txt" <<EOF
cordis-java ${VERSION} (${OS}-${ARCH}) 免安装绿色包
====================================================

本包已内置裁剪后的 Java 运行时（runtime/），无需在目标机器上安装 Java。

1. 快速启动服务
   export CORDIS_JAVA_APP_ID=<你的 API Key>
   # 以下两项可选（默认 https://api.deepseek.com 与 deepseek-flash）：
   # export CORDIS_JAVA_BASE_URL=https://api.deepseek.com
   # export CORDIS_JAVA_MODEL=deepseek-flash

   ./bin/cordis server --port 8787 --root ~/agent-ws --enable-cdp --allow-host '*'

   启动后打开浏览器访问：http://127.0.0.1:8787/

2. 启动命令行客户端
   ./bin/cordis cli

3. 常用配置（可选）
   cp cordis.config.example cordis.config   # 按需修改后直接 ./bin/cordis server

4. 全局命令（可选）
   ln -s "\$(pwd)/bin/cordis" /usr/local/bin/cordis
   cordis --version

5. 关于浏览器
   - 推荐使用 --enable-cdp（直连本机 Chrome / Chromium / Edge，无需 node）。
   - 如需 Playwright 引擎（--enable-browser），本机需有 node >= 18。
EOF

# ---------- 7. 打包 tar.gz ----------

DIR_SIZE=$(du -sh "$BUNDLE_DIR" | awk '{print $1}')
note "绿色目录已生成：$BUNDLE_DIR（$DIR_SIZE）"

if [ "$NO_ARCHIVE" -eq 0 ]; then
    (cd "$OUT_DIR" && tar -czf "$(basename "$ARCHIVE_PATH")" "$BUNDLE_NAME")
    ARC_SIZE=$(du -sh "$ARCHIVE_PATH" | awk '{print $1}')
    note "压缩包已生成：$ARCHIVE_PATH（$ARC_SIZE）"
fi

note "完成。可直接运行：\"$BUNDLE_DIR/bin/cordis\" --version"
