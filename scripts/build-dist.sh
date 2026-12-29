#!/usr/bin/env bash
#
# 构建 cordis-java 免安装绿色分发包（内置 jlink 裁剪的最小 Java 运行时，
# 目标机器无需安装 Java 环境，解压即用）。
#
# 支持目标平台（--target）：
#   macos-arm64  （别名：mac-arm / mac-arm64）   → 产出目录 + .tar.gz（含 bin/cordis）
#   macos-x64    （别名：mac-intel / mac-x64）   → 产出目录 + .tar.gz（含 bin/cordis）
#   windows-x64  （别名：windows / win / win-x64）→ 产出目录 + .zip（含 bin/cordis.bat）
#   linux-x64    （别名：linux）                 → 产出目录 + .tar.gz（含 bin/cordis）
#   linux-arm64                                  → 产出目录 + .tar.gz（含 bin/cordis）
#   （不传 --target 默认打包当前本机平台）
#
# 跨平台原理：
#   - 同 OS（例如在 Apple Silicon Mac 上打 mac-intel）：优先直接复用本机对应架构 JDK
#     （如 SDKMAN 中的 x86_64 JDK）运行 jlink；
#   - 跨 OS（例如在 Mac 上打 windows / linux）：用宿主机 jlink + 目标平台同版本 JDK 的 jmods/
#     交叉裁剪，默认自动扫描 ~/.cordis/jdks/<target>（也可用 --target-jdk 显式指定）。
#   - 若本机缺少目标平台 JDK 或版本不匹配，脚本会直接给出可复制的准备命令。
#
# 用法：
#   ./scripts/build-dist.sh                                  # 默认打包本机平台
#   ./scripts/build-dist.sh --target mac-arm                 # macOS Apple Silicon
#   ./scripts/build-dist.sh --target mac-intel               # macOS Intel
#   ./scripts/build-dist.sh --target windows                 # Windows x64（交叉打包）
#   ./scripts/build-dist.sh --target windows --target-jdk ~/jdks/jdk-21-win-x64
#   ./scripts/build-dist.sh --list-targets                   # 检查各平台在本机的就绪状态
#   ./scripts/build-dist.sh --skip-build                     # 复用已有 target/cordis-java.jar
#   ./scripts/build-dist.sh --offline                        # Maven 加 -o 离线构建
#   ./scripts/build-dist.sh --jdk /path/to/jdk               # 显式指定宿主机 jlink JDK（17+）
#   ./scripts/build-dist.sh --out dist                       # 指定输出根目录（默认 dist）
#   ./scripts/build-dist.sh --no-archive                     # 只生成目录，不打压缩包
#   ./scripts/build-dist.sh --extra-modules m1,m2
#
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
REPO_ROOT=$(cd "$SCRIPT_DIR/.." && pwd)

OUT_DIR="$REPO_ROOT/dist"
TARGET_JDKS_DIR="${CORDIS_TARGET_JDKS_DIR:-$HOME/.cordis/jdks}"
SKIP_BUILD=0
MVN_OFFLINE=0
NO_ARCHIVE=0
LIST_TARGETS=0
TARGET_ARG=""
JLINK_JDK=${JLINK_JAVA_HOME:-}
TARGET_JDK_ARG=${CORDIS_TARGET_JDK:-}
EXTRA_MODULES=""

# 最小必需模块（经 jdeps 验证 + 补齐动态/加密/信号模块；故意排除 Jackson 可选反射引用的 java.desktop）：
#   java.base        — 核心运行时
#   java.logging     — java.sql / 驱动日志基础
#   java.sql         — SQLite JDBC（sqlite-jdbc）
#   jdk.httpserver   — AgentServer（com.sun.net.httpserver.HttpServer）
#   jdk.crypto.ec    — OkHttp 访问 https:// 模型网关必需（jdeps 静态扫不出来）
#   jdk.unsupported  — AgentCli 接管 SIGINT（sun.misc.Signal）
#   jdk.charsets     — 完整字符集支持（GBK / GB18030 等中文页面与脚本输出）
BASE_MODULES="java.base,java.logging,java.sql,jdk.httpserver,jdk.crypto.ec,jdk.unsupported,jdk.charsets"

usage() {
    sed -n '2,35p' "$0" | sed 's/^# \{0,1\}//'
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
        --target|-t)
            [ $# -ge 2 ] || fail "--target 需要指定目标平台（mac-arm / mac-intel / windows / linux-x64 / linux-arm64）"
            TARGET_ARG=$2
            shift 2
            ;;
        --target=*)
            TARGET_ARG=${1#--target=}
            shift
            ;;
        --target-jdk)
            [ $# -ge 2 ] || fail "--target-jdk 需要指定目标平台 JDK 目录（或其 jmods 目录）"
            TARGET_JDK_ARG=$2
            shift 2
            ;;
        --target-jdk=*)
            TARGET_JDK_ARG=${1#--target-jdk=}
            shift
            ;;
        --list-targets)
            LIST_TARGETS=1
            shift
            ;;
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
            [ $# -ge 2 ] || fail "--jdk 需要指定宿主机 JDK 根目录"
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

# ---------- 1. 基础探测：版本、宿主机平台、目标平台归一化 ----------

detect_version() {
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

normalize_os() {
    case "$(printf '%s' "$1" | tr '[:upper:]' '[:lower:]')" in
        darwin|mac|macos|osx) echo macos ;;
        linux)                echo linux ;;
        windows|win|mingw*|msys*|cygwin*) echo windows ;;
        *) printf '%s' "$1" | tr '[:upper:]' '[:lower:]' ;;
    esac
}

normalize_arch() {
    case "$(printf '%s' "$1" | tr '[:upper:]' '[:lower:]')" in
        arm64|aarch64)            echo arm64 ;;
        x86_64|x64|amd64|intel)   echo x64 ;;
        *) printf '%s' "$1" | tr '[:upper:]' '[:lower:]' ;;
    esac
}

parse_target() {
    local raw
    raw=$(printf '%s' "$1" | tr '[:upper:]' '[:lower:]')
    case "$raw" in
        macos-arm64|mac-arm|mac-arm64|darwin-arm64)
            TARGET_OS="macos"; TARGET_ARCH="arm64" ;;
        macos-x64|mac-intel|mac-x64|mac-x86_64|darwin-x64)
            TARGET_OS="macos"; TARGET_ARCH="x64" ;;
        windows-x64|windows|win|win-x64|win64)
            TARGET_OS="windows"; TARGET_ARCH="x64" ;;
        linux-x64|linux|linux-amd64)
            TARGET_OS="linux"; TARGET_ARCH="x64" ;;
        linux-arm64|linux-aarch64)
            TARGET_OS="linux"; TARGET_ARCH="arm64" ;;
        *)
            fail "不支持的目标平台：$1（可选：mac-arm / mac-intel / windows / linux-x64 / linux-arm64）"
            ;;
    esac
}

VERSION=$(detect_version)
[ -n "$VERSION" ] || fail "无法从 pom.xml 解析版本号"
HOST_OS=$(normalize_os "$(uname -s)")
HOST_ARCH=$(normalize_arch "$(uname -m)")

# ---------- 2. JDK 元数据读取与目录解析 ----------

# 解析 JDK 根目录（兼容直接传 JDK 根、macOS 的 Contents/Home、解压后多套一层 jdk-xx/，或直接传 jmods 目录）
resolve_jdk_root() {
    local p=${1:-}
    [ -n "$p" ] && [ -d "$p" ] || return 1
    p=$(cd "$p" && pwd)

    # 若直接传入了 jmods 目录，取其父目录
    if [ "$(basename "$p")" = "jmods" ] && [ -f "$p/java.base.jmod" ]; then
        p=$(cd "$p/.." && pwd)
    fi

    if [ -d "$p/jmods" ] && [ -f "$p/release" ]; then
        printf '%s\n' "$p"
        return 0
    fi
    if [ -d "$p/Contents/Home/jmods" ] && [ -f "$p/Contents/Home/release" ]; then
        printf '%s\n' "$p/Contents/Home"
        return 0
    fi

    # 兼容直接把 zip/tar.gz 解压到目录后内部多了一层 jdk-24.0.2+12/ 的常见布局
    local sub
    for sub in "$p"/*; do
        [ -d "$sub" ] || continue
        if [ -d "$sub/jmods" ] && [ -f "$sub/release" ]; then
            printf '%s\n' "$sub"
            return 0
        fi
        if [ -d "$sub/Contents/Home/jmods" ] && [ -f "$sub/Contents/Home/release" ]; then
            printf '%s\n' "$sub/Contents/Home"
            return 0
        fi
    done
    return 1
}

read_release_prop() {
    local jdk_root=$1 key=$2
    [ -f "$jdk_root/release" ] || return 1
    awk -F= -v k="$key" '$1 == k { gsub(/^"|"$|\r/, "", $2); print $2; exit }' "$jdk_root/release"
}

jdk_full_version() {
    local v
    v=$(read_release_prop "$1" "JAVA_VERSION" || true)
    if [ -z "$v" ] && [ -x "$1/bin/java" ]; then
        v=$("$1/bin/java" -version 2>&1 | head -1 | sed -E 's/.*"([^"]+)".*/\1/')
    fi
    printf '%s\n' "$v"
}

jdk_major_from_ver() {
    local major
    major=$(printf '%s' "$1" | sed -E 's/^([0-9]+).*/\1/')
    case "$major" in
        ''|*[!0-9]*) return 1 ;;
    esac
    printf '%s\n' "$major"
}

jdk_major() {
    local v
    v=$(jdk_full_version "$1") || return 1
    jdk_major_from_ver "$v"
}

jdk_os() {
    local raw
    raw=$(read_release_prop "$1" "OS_NAME" || true)
    [ -n "$raw" ] && normalize_os "$raw" || echo ""
}

jdk_arch() {
    local raw
    raw=$(read_release_prop "$1" "OS_ARCH" || true)
    if [ -z "$raw" ] && [ -x "$1/bin/java" ]; then
        raw=$("$1/bin/java" -XshowSettings:properties -version 2>&1 \
            | awk -F= '/os\.arch =/ { gsub(/^[[:space:]]+|[[:space:]]+$/, "", $2); print $2; exit }')
    fi
    [ -n "$raw" ] && normalize_arch "$raw" || echo ""
}

# 收集本机所有可运行的 JDK 17+（按优先级排序：--jdk > JAVA_HOME > SDKMAN 开源构建 > 其他 SDKMAN > macOS java_home）
list_host_jdks() {
    local seen="|"
    emit_if_usable() {
        local raw=${1:-} root major
        [ -n "$raw" ] || return 0
        root=$(resolve_jdk_root "$raw" 2>/dev/null) || return 0
        [ -x "$root/bin/java" ] && [ -x "$root/bin/jlink" ] || return 0
        major=$(jdk_major "$root" 2>/dev/null) || return 0
        [ "$major" -ge 17 ] || return 0
        case "$seen" in
            *"|$root|"*) return 0 ;;
        esac
        seen="${seen}${root}|"
        printf '%s\n' "$root"
    }

    if [ -n "$JLINK_JDK" ]; then
        emit_if_usable "$JLINK_JDK"
        return 0
    fi

    emit_if_usable "${JAVA_HOME:-}"

    local sdk_root="${SDKMAN_DIR:-$HOME/.sdkman}/candidates/java"
    if [ -d "$sdk_root" ]; then
        local pattern candidate
        for pattern in \
            "$sdk_root"/21*-tem "$sdk_root"/21*-open "$sdk_root"/21*-amzn "$sdk_root"/21*-zulu "$sdk_root"/21*-librca "$sdk_root"/21*-graalce \
            "$sdk_root"/17*-tem "$sdk_root"/17*-open "$sdk_root"/17*-amzn "$sdk_root"/17*-zulu "$sdk_root"/17*-librca "$sdk_root"/17*-graalce \
            "$sdk_root"/24*-tem "$sdk_root"/24*-open "$sdk_root"/24*-graalce \
            "$sdk_root"/22*-tem "$sdk_root"/22*-open "$sdk_root"/22*-graalce \
            "$sdk_root"/25*-tem "$sdk_root"/25*-open "$sdk_root"/25*-graalce \
            "$sdk_root"/*-tem "$sdk_root"/*-open "$sdk_root"/*-graalce \
            "$sdk_root"/*
        do
            for candidate in $pattern; do
                [ -d "$candidate" ] || continue
                [ "$(basename "$candidate")" = "current" ] && continue
                emit_if_usable "$candidate"
            done
        done
    fi

    if [ "$HOST_OS" = "macos" ] && [ -x /usr/libexec/java_home ]; then
        local v mac_jdk
        for v in 21 17 24 22 25; do
            mac_jdk=$(/usr/libexec/java_home -v "$v" 2>/dev/null || true)
            emit_if_usable "$mac_jdk"
        done
    fi
}

# 按指定 (os, arch) 找本机可直接运行的 JDK 17+
find_native_host_jdk() {
    local want_os=$1 want_arch=$2 jdk
    while IFS= read -r jdk; do
        [ -n "$jdk" ] || continue
        if [ "$(jdk_os "$jdk")" = "$want_os" ] && [ "$(jdk_arch "$jdk")" = "$want_arch" ]; then
            printf '%s\n' "$jdk"
            return 0
        fi
    done < <(list_host_jdks)
    return 1
}

# 找交叉打包用的目标平台 JDK（含 jmods/ 且 OS/ARCH 匹配）
find_target_jdk_root() {
    local want_os=$1 want_arch=$2 target_id="${1}-${2}"
    local candidate root

    if [ -n "$TARGET_JDK_ARG" ]; then
        root=$(resolve_jdk_root "$TARGET_JDK_ARG" 2>/dev/null) \
            || fail "指定的 --target-jdk 缺少 jmods/ 或 release：$TARGET_JDK_ARG"
        local got_os got_arch
        got_os=$(jdk_os "$root")
        got_arch=$(jdk_arch "$root")
        if [ "$got_os" != "$want_os" ] || [ "$got_arch" != "$want_arch" ]; then
            fail "--target-jdk 平台不匹配：期望 ${target_id}，实际为 ${got_os:-unknown}-${got_arch:-unknown}（${root}）"
        fi
        printf '%s\n' "$root"
        return 0
    fi

    # 优先精确目录名：~/.cordis/jdks/<os>-<arch>
    if [ -d "$TARGET_JDKS_DIR/$target_id" ]; then
        if root=$(resolve_jdk_root "$TARGET_JDKS_DIR/$target_id" 2>/dev/null); then
            if [ "$(jdk_os "$root")" = "$want_os" ] && [ "$(jdk_arch "$root")" = "$want_arch" ]; then
                printf '%s\n' "$root"
                return 0
            fi
        fi
    fi

    # 再扫描 ~/.cordis/jdks/* 下匹配目标平台的任意子目录
    if [ -d "$TARGET_JDKS_DIR" ]; then
        for candidate in "$TARGET_JDKS_DIR"/*; do
            [ -d "$candidate" ] || continue
            root=$(resolve_jdk_root "$candidate" 2>/dev/null) || continue
            if [ "$(jdk_os "$root")" = "$want_os" ] && [ "$(jdk_arch "$root")" = "$want_arch" ]; then
                printf '%s\n' "$root"
                return 0
            fi
        done
    fi
    return 1
}

# 为给定的目标 JDK 挑一个版本最匹配的宿主机 jlink JDK（精确版本优先，其次同主版本）
find_host_jdk_for_target() {
    local target_root=$1
    local target_ver target_major jdk best_major=""
    target_ver=$(jdk_full_version "$target_root")
    target_major=$(jdk_major_from_ver "$target_ver") || return 1

    while IFS= read -r jdk; do
        [ -n "$jdk" ] || continue
        local hv hm
        hv=$(jdk_full_version "$jdk")
        hm=$(jdk_major_from_ver "$hv" 2>/dev/null || echo "")
        if [ "$hv" = "$target_ver" ]; then
            printf '%s\n' "$jdk"
            return 0
        fi
        if [ "$hm" = "$target_major" ] && [ -z "$best_major" ]; then
            best_major=$jdk
        fi
    done < <(list_host_jdks)

    if [ -n "$best_major" ]; then
        printf '%s\n' "$best_major"
        return 0
    fi
    return 1
}

# 输出环境不足时的清晰准备指南
print_prepare_guide() {
    local want_os=$1 want_arch=$2 reason=$3
    local target_id="${want_os}-${want_arch}"
    local adopt_os adopt_arch ext rec_major="21" host_summary="" jdk

    case "$want_os" in
        windows) adopt_os="windows"; ext="zip" ;;
        macos)   adopt_os="mac";     ext="tar.gz" ;;
        linux)   adopt_os="linux";   ext="tar.gz" ;;
        *)       adopt_os="$want_os"; ext="tar.gz" ;;
    esac
    case "$want_arch" in
        arm64) adopt_arch="aarch64" ;;
        x64)   adopt_arch="x64" ;;
        *)     adopt_arch="$want_arch" ;;
    esac

    while IFS= read -r jdk; do
        [ -n "$jdk" ] || continue
        local v o a
        v=$(jdk_full_version "$jdk")
        o=$(jdk_os "$jdk")
        a=$(jdk_arch "$jdk")
        host_summary="${host_summary}    - ${v} (${o}-${a})  $jdk\n"
    done < <(list_host_jdks)

    cat >&2 <<EOF

[build-dist] 无法打包目标平台 ${target_id}：${reason}

本机已检测到的 JDK 17+：
EOF
    if [ -n "$host_summary" ]; then
        printf '%b' "$host_summary" >&2
    else
        printf '    （无；请先安装 JDK 17/21/24）\n' >&2
    fi

    if [ "$want_os" = "macos" ] && [ "$want_arch" = "x64" ] && [ "$HOST_OS" = "macos" ]; then
        cat >&2 <<EOF

准备方式（任选其一）：
  方式 1（推荐，通过 SDKMAN 安装 x86_64 Mac JDK，本机 Rosetta 直接运行）：
    1) 在 ~/.sdkman/etc/config 中临时改为 sdkman_rosetta2_compatible=true
    2) 执行：sdk install java 21.0.6-tem   （或任一 17+/21+/24+ 版本，装完可改回 false）
    3) 重新执行：./scripts/build-dist.sh --target mac-intel

  方式 2（下载同版本 macOS x64 JDK 到缓存目录，用于交叉 jlink）：
    mkdir -p "$TARGET_JDKS_DIR/${target_id}"
    curl -fL "https://api.adoptium.net/v3/binary/latest/${rec_major}/ga/${adopt_os}/${adopt_arch}/jdk/hotspot/normal/eclipse" -o /tmp/jdk-${target_id}.${ext}
    tar -xzf /tmp/jdk-${target_id}.${ext} -C "$TARGET_JDKS_DIR/${target_id}" && rm -f /tmp/jdk-${target_id}.${ext}
    （注意：交叉 jlink 要求宿主机 JDK 与目标 JDK 版本完全一致，建议宿主机也用 sdk install java ${rec_major}.x-tem 对齐）
EOF
    elif [ "$want_os" = "windows" ]; then
        cat >&2 <<EOF

说明：SDKMAN 在 macOS/Linux 上只能拉取当前系统的 JDK，无法拉取 Windows JDK。
在 macOS/Linux 上交叉打包 Windows 需要「一对完全同版本的 Temurin JDK（宿主机 + Windows x64 jmods）」：

  第 1 步：确认本机装有 Temurin ${rec_major}（若已装其他版本的 Temurin，请把下方 ${rec_major} 换成对应主版本）：
    sdk list java | grep -- '-tem'
    sdk install java 21.0.6-tem     # 装完后记下具体版本号，如 21.0.6

  第 2 步：下载同一版本的 Windows x64 JDK（Temurin）解压到默认缓存目录：
    mkdir -p "$TARGET_JDKS_DIR/${target_id}"
    curl -fL "https://api.adoptium.net/v3/binary/latest/${rec_major}/ga/windows/x64/jdk/hotspot/normal/eclipse" -o /tmp/jdk-win-x64.zip
    unzip -q /tmp/jdk-win-x64.zip -d "$TARGET_JDKS_DIR/${target_id}" && rm -f /tmp/jdk-win-x64.zip

  第 3 步：再次打包（脚本会自动匹配同版本宿主机 JDK 与缓存目录）：
    ./scripts/build-dist.sh --target windows --skip-build
    # 或显式指定路径：
    ./scripts/build-dist.sh --target windows --skip-build --target-jdk "$TARGET_JDKS_DIR/${target_id}"
EOF
    else
        cat >&2 <<EOF

准备方式：
  1) 准备一份与本机 JDK 版本完全一致的 ${target_id} OpenJDK/Temurin（含 jmods/ 目录）：
     mkdir -p "$TARGET_JDKS_DIR/${target_id}"
     curl -fL "https://api.adoptium.net/v3/binary/latest/${rec_major}/ga/${adopt_os}/${adopt_arch}/jdk/hotspot/normal/eclipse" -o /tmp/jdk-${target_id}.${ext}
     tar -xzf /tmp/jdk-${target_id}.${ext} -C "$TARGET_JDKS_DIR/${target_id}" && rm -f /tmp/jdk-${target_id}.${ext}
  2) 确保本机通过 SDKMAN 也装有同版本的 Temurin JDK（如 sdk install java ${rec_major}.x-tem）
  3) 重新执行：./scripts/build-dist.sh --target ${target_id} --skip-build
EOF
    fi
    printf '\n' >&2
    exit 1
}

# ---------- 3. --list-targets 模式 ----------

if [ "$LIST_TARGETS" -eq 1 ]; then
    printf '宿主机平台：%s-%s\n' "$HOST_OS" "$HOST_ARCH"
    printf '目标 JDK 缓存目录：%s\n\n' "$TARGET_JDKS_DIR"
    printf '%-14s %-10s %s\n' "目标平台" "状态" "详情"
    printf '%-14s %-10s %s\n' "--------------" "----------" "----------------------------------------"
    for tid in macos-arm64 macos-x64 windows-x64 linux-x64 linux-arm64; do
        tos=${tid%-*}
        tarch=${tid#*-}
        if [ "$tos" = "$HOST_OS" ] && njdk=$(find_native_host_jdk "$tos" "$tarch"); then
            printf '%-14s %-10s %s\n' "$tid" "就绪" "本机 JDK $(jdk_full_version "$njdk")（${njdk}）"
        elif tjdk=$(find_target_jdk_root "$tos" "$tarch" 2>/dev/null); then
            tver=$(jdk_full_version "$tjdk")
            if hjdk=$(find_host_jdk_for_target "$tjdk"); then
                hver=$(jdk_full_version "$hjdk")
                if [ "$hver" = "$tver" ]; then
                    printf '%-14s %-10s %s\n' "$tid" "就绪(交叉)" "目标 jmods ${tver} + 宿主机 ${hver}"
                else
                    printf '%-14s %-10s %s\n' "$tid" "版本偏差" "目标 jmods ${tver}，宿主机仅找到 ${hver}（建议对齐小版本）"
                fi
            else
                printf '%-14s %-10s %s\n' "$tid" "缺宿主JDK" "已有目标 jmods ${tver}，缺同主版本宿主机 JDK"
            fi
        else
            printf '%-14s %-10s %s\n' "$tid" "需准备" "运行 ./scripts/build-dist.sh --target ${tid} 查看准备命令"
        fi
    done
    exit 0
fi

# ---------- 4. 确定目标平台与宿主机/目标 JDK ----------

if [ -n "$TARGET_ARG" ]; then
    parse_target "$TARGET_ARG"
else
    TARGET_OS=$HOST_OS
    TARGET_ARCH=$HOST_ARCH
fi
TARGET_ID="${TARGET_OS}-${TARGET_ARCH}"

HOST_JLINK_JDK=""
TARGET_JMODS=""
CROSS_MODE=0

if [ "$TARGET_OS" = "$HOST_OS" ] && [ -z "$TARGET_JDK_ARG" ]; then
    if HOST_JLINK_JDK=$(find_native_host_jdk "$TARGET_OS" "$TARGET_ARCH"); then
        TARGET_JMODS="$HOST_JLINK_JDK/jmods"
        CROSS_MODE=0
    fi
fi

if [ -z "$HOST_JLINK_JDK" ]; then
    CROSS_MODE=1
    TARGET_JDK_ROOT=""
    if ! TARGET_JDK_ROOT=$(find_target_jdk_root "$TARGET_OS" "$TARGET_ARCH"); then
        print_prepare_guide "$TARGET_OS" "$TARGET_ARCH" "未找到 ${TARGET_ID} 的目标平台 JDK（含 jmods/）"
    fi
    TARGET_JMODS="$TARGET_JDK_ROOT/jmods"
    if ! HOST_JLINK_JDK=$(find_host_jdk_for_target "$TARGET_JDK_ROOT"); then
        TARGET_VER=$(jdk_full_version "$TARGET_JDK_ROOT")
        print_prepare_guide "$TARGET_OS" "$TARGET_ARCH" \
            "已找到目标 JDK（${TARGET_VER}，位于 ${TARGET_JDK_ROOT}），但本机缺少同主版本的宿主机 jlink JDK"
    fi
fi

HOST_VER=$(jdk_full_version "$HOST_JLINK_JDK")
JDK_MAJOR=$(jdk_major_from_ver "$HOST_VER")
if [ "$CROSS_MODE" -eq 1 ]; then
    TARGET_VER=$(jdk_full_version "$TARGET_JDK_ROOT")
    note "交叉构建目标 ${TARGET_ID}：宿主机 jlink JDK ${HOST_VER}（${HOST_JLINK_JDK}） + 目标 jmods ${TARGET_VER}（${TARGET_JMODS}）"
    if [ "$HOST_VER" != "$TARGET_VER" ]; then
        note "警告：宿主机版本（${HOST_VER}）与目标 jmods 版本（${TARGET_VER}）小版本不一致，JDK 20+ 的 jlink 可能会拒绝裁剪"
    fi
else
    note "构建目标 ${TARGET_ID}：使用 JDK ${HOST_VER}（${HOST_JLINK_JDK}）"
fi

# ---------- 5. 构建 fat jar ----------

JAR_PATH="$REPO_ROOT/target/cordis-java.jar"
if [ "$SKIP_BUILD" -eq 0 ]; then
    note "执行 Maven 打包（target/cordis-java.jar）..."
    MVN_ARGS=(-q -DskipTests package)
    if [ "$MVN_OFFLINE" -eq 1 ]; then
        MVN_ARGS=(-o "${MVN_ARGS[@]}")
    fi
    (cd "$REPO_ROOT" && mvn "${MVN_ARGS[@]}")
fi
[ -f "$JAR_PATH" ] || fail "找不到 ${JAR_PATH}（去掉 --skip-build 或先执行 mvn package -DskipTests）"

# ---------- 6. jlink 裁剪最小运行时 ----------

BUNDLE_NAME="cordis-java-${VERSION}-${TARGET_ID}"
BUNDLE_DIR="$OUT_DIR/$BUNDLE_NAME"
if [ "$TARGET_OS" = "windows" ]; then
    ARCHIVE_PATH="$OUT_DIR/${BUNDLE_NAME}.zip"
else
    ARCHIVE_PATH="$OUT_DIR/${BUNDLE_NAME}.tar.gz"
fi

mkdir -p "$OUT_DIR"
rm -rf "$BUNDLE_DIR"
mkdir -p "$BUNDLE_DIR/bin" "$BUNDLE_DIR/lib"

cp "$JAR_PATH" "$BUNDLE_DIR/lib/cordis-java.jar"

MODULES="$BASE_MODULES"
if [ -n "$EXTRA_MODULES" ]; then
    MODULES="${MODULES},${EXTRA_MODULES}"
fi

if [ "$JDK_MAJOR" -ge 21 ]; then
    COMPRESS_FLAG="--compress=zip-6"
else
    COMPRESS_FLAG="--compress=2"
fi

note "裁剪最小 runtime（模块：${MODULES}）..."
JLINK_LOG=$(mktemp)
if ! "$HOST_JLINK_JDK/bin/jlink" \
    --module-path "$TARGET_JMODS" \
    --add-modules "$MODULES" \
    --strip-debug \
    --no-man-pages \
    --no-header-files \
    "$COMPRESS_FLAG" \
    --output "$BUNDLE_DIR/runtime" >"$JLINK_LOG" 2>&1
then
    cat "$JLINK_LOG" >&2
    rm -f "$JLINK_LOG"
    rm -rf "$BUNDLE_DIR"
    if [ "$CROSS_MODE" -eq 1 ]; then
        cat >&2 <<EOF

[build-dist] 交叉 jlink 失败。最常见原因是宿主机 JDK（${HOST_VER}）与目标平台 jmods（${TARGET_VER:-未知}）的小版本不一致。
请让两边使用完全相同的发行版与小版本（例如都用 Temurin 21.0.6：本机 sdk install java 21.0.6-tem，目标也下载 21.0.6 的 ${TARGET_ID} 压缩包）。
EOF
    fi
    exit 1
fi
rm -f "$JLINK_LOG"

# ---------- 7. 生成平台启动脚本与说明 ----------

write_posix_launcher() {
    cat > "$BUNDLE_DIR/bin/cordis" <<'EOF'
#!/usr/bin/env bash
#
# cordis-java 免安装绿色包统一入口：始终使用随包附带的 runtime/bin/java，
# 不依赖目标机器是否安装 Java 环境。配置文件（cordis.config）由 Java 侧原生解析，
# 本脚本通过 -Dcordis.home 告知安装根目录（先查同级 cordis.config，再查当前目录）。
#
# 用法：
#   cordis app [选项...]           # 启动服务并弹出无地址栏独立桌面窗口（关窗自动停服）
#   cordis server [选项...]        # 启动 AgentServer（支持 --config / --no-config）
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
    printf 'cordis-java %s (%s)\n' "@@CORDIS_VERSION@@" "@@TARGET_ID@@"
    "$JAVA_BIN" -version 2>&1 | sed 's/^/  /'
    exit 0
fi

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

PORT_MIN=8000
PORT_MAX=9000

is_port_free() {
    local host="${1:-127.0.0.1}" port="$2"
    if command -v python3 >/dev/null 2>&1; then
        python3 - "$host" "$port" <<'PY' >/dev/null 2>&1
import socket, sys
host, port = sys.argv[1], int(sys.argv[2])
if host in ("", "localhost"):
    host = "127.0.0.1"
family = socket.AF_INET6 if ":" in host else socket.AF_INET
addr = host.strip("[]")
s = socket.socket(family, socket.SOCK_STREAM)
try:
    s.bind((addr, port))
except OSError:
    sys.exit(1)
finally:
    s.close()
PY
        return $?
    fi
    if command -v perl >/dev/null 2>&1; then
        perl -MSocket -e '
            my ($host, $port) = @ARGV;
            $host = "127.0.0.1" if !$host || $host eq "localhost";
            my $ip = inet_aton($host) or exit 1;
            socket(my $s, PF_INET, SOCK_STREAM, getprotobyname("tcp")) or exit 1;
            my $ok = bind($s, sockaddr_in($port, $ip)) ? 1 : 0;
            close($s);
            exit($ok ? 0 : 1);
        ' "$host" "$port" >/dev/null 2>&1
        return $?
    fi
    if command -v nc >/dev/null 2>&1; then
        ! nc -z "${host:-127.0.0.1}" "$port" >/dev/null 2>&1
        return $?
    fi
    return 0
}

find_available_port() {
    local host="${1:-127.0.0.1}" min="${2:-$PORT_MIN}" max="${3:-$PORT_MAX}"
    if command -v python3 >/dev/null 2>&1; then
        python3 - "$host" "$min" "$max" <<'PY'
import socket, sys
host, lo, hi = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
if host in ("", "localhost"):
    host = "127.0.0.1"
family = socket.AF_INET6 if ":" in host else socket.AF_INET
addr = host.strip("[]")
for port in range(lo, hi + 1):
    s = socket.socket(family, socket.SOCK_STREAM)
    try:
        s.bind((addr, port))
        print(port)
        sys.exit(0)
    except OSError:
        pass
    finally:
        s.close()
sys.exit(1)
PY
        return $?
    fi
    if command -v perl >/dev/null 2>&1; then
        perl -MSocket -e '
            my ($host, $lo, $hi) = @ARGV;
            $host = "127.0.0.1" if !$host || $host eq "localhost";
            my $ip = inet_aton($host) or exit 1;
            for my $p ($lo .. $hi) {
                socket(my $s, PF_INET, SOCK_STREAM, getprotobyname("tcp")) or next;
                if (bind($s, sockaddr_in($p, $ip))) {
                    close($s);
                    print "$p\n";
                    exit 0;
                }
                close($s);
            }
            exit 1;
        ' "$host" "$min" "$max"
        return $?
    fi
    local p="$min"
    while [ "$p" -le "$max" ]; do
        if is_port_free "$host" "$p"; then
            printf '%s\n' "$p"
            return 0
        fi
        p=$((p + 1))
    done
    return 1
}

read_config_value() {
    local file="$1" target_key="$2"
    [ -f "$file" ] || return 0
    awk -F= -v k="$target_key" '
        NR == 1 { sub(/^\xef\xbb\xbf/, "") }
        {
            line = $0
            sub(/^[ \t]+/, "", line)
            sub(/[ \t\r]+$/, "", line)
            if (line == "" || substr(line, 1, 1) == "#") next
            eq = index(line, "=")
            if (eq <= 1) next
            key = substr(line, 1, eq - 1)
            val = substr(line, eq + 1)
            sub(/[ \t]+$/, "", key)
            sub(/^[ \t]+/, "", val)
            if (key == k) found = val
        }
        END { if (found != "") print found }
    ' "$file"
}

resolve_auto_port_args() {
    AUTO_PORT_ARGS=()
    local has_port=0 no_config=0 cfg_file="" bind_host=""
    while [ $# -gt 0 ]; do
        case "$1" in
            --help|-h) return 0 ;;
            --port) has_port=1; shift ;;
            --port=*) has_port=1 ;;
            --bind) shift; [ $# -gt 0 ] && bind_host="$1" ;;
            --bind=*) bind_host="${1#--bind=}" ;;
            --no-config) no_config=1 ;;
            --config|-c) shift; [ $# -gt 0 ] && cfg_file="$1" ;;
            --config=*) cfg_file="${1#--config=}" ;;
        esac
        shift || true
    done
    [ "$has_port" -eq 0 ] || return 0

    local resolved_cfg=""
    if [ "$no_config" -eq 0 ]; then
        if [ -n "$cfg_file" ]; then
            resolved_cfg="$cfg_file"
        elif [ -n "${CORDIS_CONFIG:-}" ]; then
            resolved_cfg="$CORDIS_CONFIG"
        elif [ -f "$DIST_HOME/cordis.config" ]; then
            resolved_cfg="$DIST_HOME/cordis.config"
        elif [ -f "./cordis.config" ]; then
            resolved_cfg="./cordis.config"
        fi
    fi

    local cfg_port=""
    if [ -n "$resolved_cfg" ] && [ -f "$resolved_cfg" ]; then
        cfg_port=$(read_config_value "$resolved_cfg" "port")
        if [ -z "$bind_host" ]; then
            bind_host=$(read_config_value "$resolved_cfg" "bind")
        fi
    fi
    [ -n "$bind_host" ] || bind_host="127.0.0.1"

    if [ -n "$cfg_port" ]; then
        case "$cfg_port" in
            0) return 0 ;;
            *[!0-9]*) return 0 ;;
            *)
                if is_port_free "$bind_host" "$cfg_port"; then
                    return 0
                fi
                ;;
        esac
    fi

    local chosen=""
    if ! chosen=$(find_available_port "$bind_host" "$PORT_MIN" "$PORT_MAX"); then
        fail "在 ${PORT_MIN}-${PORT_MAX} 范围内未找到可用端口，请通过 --port 手动指定"
    fi
    if [ -n "$cfg_port" ]; then
        note "配置端口 ${cfg_port} 已被占用，自动选用可用端口 ${chosen}"
    else
        note "自动选用可用端口 ${chosen}"
    fi
    AUTO_PORT_ARGS=(--port "$chosen")
}

find_app_browser() {
    if [ -n "${CORDIS_APP_BROWSER:-}" ]; then
        if [ -x "$CORDIS_APP_BROWSER" ]; then
            printf '%s\n' "$CORDIS_APP_BROWSER"
            return 0
        fi
        if command -v "$CORDIS_APP_BROWSER" >/dev/null 2>&1; then
            command -v "$CORDIS_APP_BROWSER"
            return 0
        fi
        fail "CORDIS_APP_BROWSER 指向的可执行文件不可用：$CORDIS_APP_BROWSER"
    fi
    local candidate
    if [ "$(uname -s)" = "Darwin" ]; then
        for candidate in \
            "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" \
            "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge" \
            "/Applications/Chromium.app/Contents/MacOS/Chromium" \
            "/Applications/Brave Browser.app/Contents/MacOS/Brave Browser"
        do
            if [ -x "$candidate" ]; then
                printf '%s\n' "$candidate"
                return 0
            fi
        done
    else
        for candidate in google-chrome google-chrome-stable microsoft-edge chromium chromium-browser brave-browser; do
            if command -v "$candidate" >/dev/null 2>&1; then
                command -v "$candidate"
                return 0
            fi
        done
    fi
    return 1
}

run_app() {
    if [ "${1:-}" = "--help" ] || [ "${1:-}" = "-h" ]; then
        cat <<'HELP'
用法: cordis app [AgentServer 选项...]

启动 AgentServer 并以无地址栏独立窗口（Chrome / Edge --app 模式）打开网页控制台；
退出窗口（macOS 按 Cmd+Q，Linux 关闭窗口）或按 Ctrl-C 时自动停止后台服务。
所有额外参数与 cordis.config 均透传给 server。

可选环境变量：
  CORDIS_APP_BROWSER   显式指定 Chrome / Edge / Chromium 可执行文件路径
  CORDIS_APP_SIZE      初始窗口尺寸（默认 1280,820）
  CORDIS_APP_PROFILE   独立浏览器配置目录（默认 ~/.cordis/app-profile）
HELP
        return 0
    fi

    # 不能用 local：trap cleanup EXIT 在函数返回后才执行，set -u 下会报 unbound variable
    APP_LOG_FILE=$(mktemp)
    APP_SERVER_PID=""
    APP_BROWSER_PID=""
    APP_TAIL_PID=""

    cleanup_app() {
        if [ -n "${APP_TAIL_PID:-}" ]; then
            kill "$APP_TAIL_PID" 2>/dev/null || true
            APP_TAIL_PID=""
        fi
        if [ -n "${APP_BROWSER_PID:-}" ] && kill -0 "$APP_BROWSER_PID" 2>/dev/null; then
            kill "$APP_BROWSER_PID" 2>/dev/null || true
            APP_BROWSER_PID=""
        fi
        if [ -n "${APP_SERVER_PID:-}" ] && kill -0 "$APP_SERVER_PID" 2>/dev/null; then
            kill "$APP_SERVER_PID" 2>/dev/null || true
            local i=0
            while [ "$i" -lt 30 ] && kill -0 "$APP_SERVER_PID" 2>/dev/null; do
                sleep 0.1
                i=$((i + 1))
            done
            if kill -0 "$APP_SERVER_PID" 2>/dev/null; then
                kill -9 "$APP_SERVER_PID" 2>/dev/null || true
            fi
            APP_SERVER_PID=""
        fi
        if [ -n "${APP_LOG_FILE:-}" ]; then
            rm -f "$APP_LOG_FILE"
            APP_LOG_FILE=""
        fi
    }
    trap cleanup_app EXIT INT TERM

    resolve_auto_port_args "$@"

    "$JAVA_BIN" ${JVM_EXTRA[@]+"${JVM_EXTRA[@]}"} ${JAVA_OPTS:-} \
        "-Dcordis.home=$DIST_HOME" -jar "$JAR" server "$@" ${AUTO_PORT_ARGS[@]+"${AUTO_PORT_ARGS[@]}"} >"$APP_LOG_FILE" 2>&1 &
    APP_SERVER_PID=$!

    local url="" waited=0
    while [ "$waited" -lt 300 ]; do
        url=$(grep -Eo '网页控制台：[[:space:]]*http://[^[:space:]]+' "$APP_LOG_FILE" 2>/dev/null \
            | head -1 | sed -E 's/.*(http:\/\/[^[:space:]]+).*/\1/' || true)
        if [ -n "$url" ]; then
            break
        fi
        if ! kill -0 "$APP_SERVER_PID" 2>/dev/null; then
            cat "$APP_LOG_FILE" >&2
            local code=1
            wait "$APP_SERVER_PID" || code=$?
            APP_SERVER_PID=""
            exit "$code"
        fi
        sleep 0.1
        waited=$((waited + 1))
    done

    cat "$APP_LOG_FILE"
    if [ -z "$url" ]; then
        fail "等待服务就绪超时（30s），请检查上方日志"
    fi

    local printed_lines
    printed_lines=$(wc -l < "$APP_LOG_FILE" | tr -d ' ')
    tail -n "+$((printed_lines + 1))" -f "$APP_LOG_FILE" &
    APP_TAIL_PID=$!

    local app_size="${CORDIS_APP_SIZE:-1280,820}"
    local native_app="$DIST_HOME/Cordis.app/Contents/MacOS/Cordis"
    if [ -z "${CORDIS_APP_BROWSER:-}" ] && [ "$(uname -s)" = "Darwin" ] && [ -x "$native_app" ]; then
        note "启动原生桌面窗口（Cordis.app）：${url}（关闭窗口或按 Ctrl-C 退出）"
        "$native_app" "$url" "$app_size" >/dev/null 2>&1 &
        APP_BROWSER_PID=$!
        wait "$APP_BROWSER_PID" 2>/dev/null || true
        APP_BROWSER_PID=""
        return 0
    fi

    local browser_bin=""
    if browser_bin=$(find_app_browser); then
        local profile_dir="${CORDIS_APP_PROFILE:-$HOME/.cordis/app-profile}"
        mkdir -p "$profile_dir"
        note "启动独立窗口：${url}（关闭应用窗口或按 Ctrl-C 退出）"
        local start_sec elapsed
        start_sec=$(date +%s)
        "$browser_bin" \
            "--app=$url" \
            "--user-data-dir=$profile_dir" \
            "--window-size=$app_size" \
            --no-first-run \
            --no-default-browser-check >/dev/null 2>&1 &
        APP_BROWSER_PID=$!
        wait "$APP_BROWSER_PID" 2>/dev/null || true
        APP_BROWSER_PID=""
        elapsed=$(($(date +%s) - start_sec))
        if [ "$elapsed" -lt 2 ] && kill -0 "$APP_SERVER_PID" 2>/dev/null; then
            note "窗口已交给已有实例打开，按 Ctrl-C 停止后台服务"
            wait "$APP_SERVER_PID" 2>/dev/null || true
        fi
    else
        note "未检测到 Chrome / Edge / Chromium，改用系统默认浏览器打开：${url}"
        if [ "$(uname -s)" = "Darwin" ]; then
            open "$url" >/dev/null 2>&1 || true
        elif command -v xdg-open >/dev/null 2>&1; then
            xdg-open "$url" >/dev/null 2>&1 || true
        fi
        note "按 Ctrl-C 停止后台服务"
        wait "$APP_SERVER_PID" 2>/dev/null || true
    fi
}

if [ "${1:-}" = "app" ]; then
    shift
    run_app "$@"
    exit $?
fi

if [ "${1:-}" = "server" ]; then
    shift
    resolve_auto_port_args "$@"
    exec "$JAVA_BIN" ${JVM_EXTRA[@]+"${JVM_EXTRA[@]}"} ${JAVA_OPTS:-} \
        "-Dcordis.home=$DIST_HOME" -jar "$JAR" server "$@" ${AUTO_PORT_ARGS[@]+"${AUTO_PORT_ARGS[@]}"}
fi

exec "$JAVA_BIN" ${JVM_EXTRA[@]+"${JVM_EXTRA[@]}"} ${JAVA_OPTS:-} \
    "-Dcordis.home=$DIST_HOME" -jar "$JAR" "$@"
EOF
    sed "s/@@CORDIS_VERSION@@/${VERSION}/g; s/@@TARGET_ID@@/${TARGET_ID}/g" \
        "$BUNDLE_DIR/bin/cordis" > "$BUNDLE_DIR/bin/cordis.tmp"
    mv "$BUNDLE_DIR/bin/cordis.tmp" "$BUNDLE_DIR/bin/cordis"
    chmod +x "$BUNDLE_DIR/bin/cordis"
}

write_windows_launcher() {
    local native_flag=""
    if [ "$JDK_MAJOR" -ge 24 ]; then
        native_flag="--enable-native-access=ALL-UNNAMED"
    fi
    cat > "$BUNDLE_DIR/bin/cordis.bat" <<'EOF'
@echo off
setlocal EnableExtensions
chcp 65001 >nul 2>&1

for %%I in ("%~dp0..") do set "DIST_HOME=%%~fI"
set "JAVA_BIN=%DIST_HOME%\runtime\bin\java.exe"
set "JAR=%DIST_HOME%\lib\cordis-java.jar"
set "JVM_EXTRA=@@WIN_NATIVE_FLAG@@ -Dfile.encoding=UTF-8"

if not exist "%JAVA_BIN%" (
    echo [cordis] 找不到内置 Java 运行时：%JAVA_BIN% 1>&2
    exit /b 1
)
if not exist "%JAR%" (
    echo [cordis] 找不到核心包：%JAR% 1>&2
    exit /b 1
)

if /I "%~1"=="--version" goto :show_version
if /I "%~1"=="-v" goto :show_version
if /I "%~1"=="app" goto :run_app
if /I "%~1"=="server" goto :run_server

"%JAVA_BIN%" %JVM_EXTRA% %JAVA_OPTS% "-Dcordis.home=%DIST_HOME%" -jar "%JAR%" %*
exit /b %ERRORLEVEL%

:run_server
set "AUTO_PORT="
for /f "usebackq delims=" %%P in (`powershell -NoProfile -ExecutionPolicy Bypass -File "%DIST_HOME%\bin\cordis-app.ps1" -DistHome "%DIST_HOME%" -JavaBin "%JAVA_BIN%" -JarPath "%JAR%" -ProbePortOnly %*`) do set "AUTO_PORT=%%P"
if defined AUTO_PORT (
    "%JAVA_BIN%" %JVM_EXTRA% %JAVA_OPTS% "-Dcordis.home=%DIST_HOME%" -jar "%JAR%" %* --port %AUTO_PORT%
) else (
    "%JAVA_BIN%" %JVM_EXTRA% %JAVA_OPTS% "-Dcordis.home=%DIST_HOME%" -jar "%JAR%" %*
)
exit /b %ERRORLEVEL%

:run_app
powershell -NoProfile -ExecutionPolicy Bypass -File "%DIST_HOME%\bin\cordis-app.ps1" -DistHome "%DIST_HOME%" -JavaBin "%JAVA_BIN%" -JarPath "%JAR%" -JvmExtra "%JVM_EXTRA%" %*
exit /b %ERRORLEVEL%

:show_version
echo cordis-java @@CORDIS_VERSION@@ (@@TARGET_ID@@)
"%JAVA_BIN%" -version
exit /b 0
EOF
    sed "s/@@CORDIS_VERSION@@/${VERSION}/g; s/@@TARGET_ID@@/${TARGET_ID}/g; s|@@WIN_NATIVE_FLAG@@|${native_flag}|g" \
        "$BUNDLE_DIR/bin/cordis.bat" > "$BUNDLE_DIR/bin/cordis.bat.tmp"
    mv "$BUNDLE_DIR/bin/cordis.bat.tmp" "$BUNDLE_DIR/bin/cordis.bat"

    cat > "$BUNDLE_DIR/bin/cordis-app.ps1" <<'EOF'
param(
    [Parameter(Mandatory = $true)][string]$DistHome,
    [Parameter(Mandatory = $true)][string]$JavaBin,
    [Parameter(Mandatory = $true)][string]$JarPath,
    [string]$JvmExtra = "",
    [switch]$ProbePortOnly,
    [Parameter(ValueFromRemainingArguments = $true)][string[]]$RawArgs
)

$ErrorActionPreference = "Stop"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

# RawArgs[0] 是来自 cordis.bat %* 的子命令名（"app" 或 "server"）
$ServerArgs = @()
if ($RawArgs -and $RawArgs.Count -gt 1) {
    $ServerArgs = $RawArgs[1..($RawArgs.Count - 1)]
}

function Test-TcpPortFree([string]$BindHost, [int]$Port) {
    $ip = [System.Net.IPAddress]::Loopback
    if ($BindHost -eq "0.0.0.0") {
        $ip = [System.Net.IPAddress]::Any
    } elseif ($BindHost -eq "::" -or $BindHost -eq "[::]") {
        $ip = [System.Net.IPAddress]::IPv6Any
    } elseif ($BindHost -and $BindHost -ne "localhost") {
        $clean = $BindHost.Trim('[', ']')
        $parsed = $null
        if ([System.Net.IPAddress]::TryParse($clean, [ref]$parsed)) {
            $ip = $parsed
        }
    }
    $listener = $null
    try {
        $listener = New-Object System.Net.Sockets.TcpListener($ip, $Port)
        $listener.ExclusiveAddressUse = $true
        $listener.Start()
        return $true
    } catch {
        return $false
    } finally {
        if ($listener) {
            try { $listener.Stop() } catch {}
        }
    }
}

function Find-AvailablePort([string]$BindHost = "127.0.0.1", [int]$MinPort = 8000, [int]$MaxPort = 9000) {
    for ($p = $MinPort; $p -le $MaxPort; $p++) {
        if (Test-TcpPortFree $BindHost $p) {
            return $p
        }
    }
    throw "[cordis] 在 ${MinPort}-${MaxPort} 范围内未找到可用端口，请通过 --port 手动指定"
}

function Read-ConfigValue([string]$FilePath, [string]$Key) {
    if (-not $FilePath -or -not (Test-Path -LiteralPath $FilePath)) { return "" }
    $found = ""
    foreach ($raw in [System.IO.File]::ReadAllLines($FilePath, [System.Text.Encoding]::UTF8)) {
        $line = $raw.TrimStart([char]0xFEFF).Trim()
        if (-not $line -or $line.StartsWith("#")) { continue }
        $eq = $line.IndexOf('=')
        if ($eq -le 0) { continue }
        $k = $line.Substring(0, $eq).Trim()
        $v = $line.Substring($eq + 1).Trim()
        if ($k -eq $Key) { $found = $v }
    }
    return $found
}

function Resolve-AutoPort([string[]]$ArgsList) {
    $hasPort = $false
    $noConfig = $false
    $cfgFile = ""
    $bindHost = ""
    for ($i = 0; $i -lt $ArgsList.Count; $i++) {
        $a = $ArgsList[$i]
        if ($a -eq "--help" -or $a -eq "-h") { return $null }
        elseif ($a -eq "--port" -or $a.StartsWith("--port=")) { $hasPort = $true }
        elseif ($a -eq "--no-config") { $noConfig = $true }
        elseif ($a -eq "--bind" -and ($i + 1) -lt $ArgsList.Count) { $i++; $bindHost = $ArgsList[$i] }
        elseif ($a.StartsWith("--bind=")) { $bindHost = $a.Substring(7) }
        elseif (($a -eq "--config" -or $a -eq "-c") -and ($i + 1) -lt $ArgsList.Count) { $i++; $cfgFile = $ArgsList[$i] }
        elseif ($a.StartsWith("--config=")) { $cfgFile = $a.Substring(9) }
    }
    if ($hasPort) { return $null }

    $resolvedCfg = ""
    if (-not $noConfig) {
        if ($cfgFile) { $resolvedCfg = $cfgFile }
        elseif ($env:CORDIS_CONFIG) { $resolvedCfg = $env:CORDIS_CONFIG }
        elseif (Test-Path -LiteralPath (Join-Path $DistHome "cordis.config")) { $resolvedCfg = Join-Path $DistHome "cordis.config" }
        elseif (Test-Path -LiteralPath ".\cordis.config") { $resolvedCfg = ".\cordis.config" }
    }

    $cfgPort = ""
    if ($resolvedCfg) {
        $cfgPort = Read-ConfigValue $resolvedCfg "port"
        if (-not $bindHost) { $bindHost = Read-ConfigValue $resolvedCfg "bind" }
    }
    if (-not $bindHost) { $bindHost = "127.0.0.1" }

    if ($cfgPort) {
        if ($cfgPort -eq "0") { return $null }
        $parsedPort = 0
        if ([int]::TryParse($cfgPort, [ref]$parsedPort) -and $parsedPort -gt 0) {
            if (Test-TcpPortFree $bindHost $parsedPort) { return $null }
        } else {
            return $null
        }
    }

    $chosen = Find-AvailablePort $bindHost 8000 9000
    if ($cfgPort) {
        [Console]::Error.WriteLine("[cordis] 配置端口 $cfgPort 已被占用，自动选用可用端口 $chosen")
    } else {
        [Console]::Error.WriteLine("[cordis] 自动选用可用端口 $chosen")
    }
    return $chosen
}

if ($ProbePortOnly) {
    $autoPort = Resolve-AutoPort $ServerArgs
    if ($null -ne $autoPort) {
        [Console]::Out.WriteLine($autoPort)
    }
    exit 0
}

if ($ServerArgs.Count -gt 0 -and ($ServerArgs[0] -eq "--help" -or $ServerArgs[0] -eq "-h")) {
    Write-Host @"
用法: cordis.bat app [AgentServer 选项...]

启动 AgentServer 并以无地址栏独立窗口（Edge / Chrome --app 模式）打开网页控制台；
关闭窗口或按 Ctrl-C 时自动停止后台服务。所有额外参数与 cordis.config 均透传给 server。

可选环境变量：
  CORDIS_APP_BROWSER   显式指定 Edge / Chrome 可执行文件路径
  CORDIS_APP_SIZE      初始窗口尺寸（默认 1280,820）
  CORDIS_APP_PROFILE   独立浏览器配置目录（默认 %USERPROFILE%\.cordis\app-profile）
"@
    exit 0
}

function Find-AppBrowser {
    if ($env:CORDIS_APP_BROWSER) {
        if (Test-Path -LiteralPath $env:CORDIS_APP_BROWSER) {
            return $env:CORDIS_APP_BROWSER
        }
        $cmd = Get-Command $env:CORDIS_APP_BROWSER -ErrorAction SilentlyContinue
        if ($cmd) { return $cmd.Source }
        throw "[cordis] CORDIS_APP_BROWSER 不可用：$($env:CORDIS_APP_BROWSER)"
    }
    $candidates = @(
        "$env:ProgramFiles (x86)\Microsoft\Edge\Application\msedge.exe",
        "$env:ProgramFiles\Microsoft\Edge\Application\msedge.exe",
        "$env:ProgramFiles\Google\Chrome\Application\chrome.exe",
        "$env:ProgramFiles (x86)\Google\Chrome\Application\chrome.exe",
        "$env:LOCALAPPDATA\Google\Chrome\Application\chrome.exe",
        "$env:ProgramFiles\BraveSoftware\Brave-Browser\Application\brave.exe"
    )
    foreach ($p in $candidates) {
        if ($p -and (Test-Path -LiteralPath $p)) {
            return $p
        }
    }
    return $null
}

function Quote-Arg([string]$a) {
    if ($null -eq $a -or $a -eq "") { return '""' }
    if ($a -notmatch '[\s"]') { return $a }
    return '"' + ($a -replace '(\\*)"', '$1$1\"' -replace '(\\+)$', '$1$1') + '"'
}

$autoPort = Resolve-AutoPort $ServerArgs
if ($null -ne $autoPort) {
    $ServerArgs = @($ServerArgs) + @("--port", "$autoPort")
}

$jvmTokens = @()
if ($JvmExtra) { $jvmTokens += ($JvmExtra -split '\s+' | Where-Object { $_ -ne "" }) }
if ($env:JAVA_OPTS) { $jvmTokens += ($env:JAVA_OPTS -split '\s+' | Where-Object { $_ -ne "" }) }
$allJavaArgs = @()
$allJavaArgs += $jvmTokens
$allJavaArgs += "-Dcordis.home=$DistHome"
$allJavaArgs += "-jar"
$allJavaArgs += $JarPath
$allJavaArgs += "server"
$allJavaArgs += $ServerArgs

$psi = New-Object System.Diagnostics.ProcessStartInfo
$psi.FileName = $JavaBin
$psi.Arguments = (($allJavaArgs | ForEach-Object { Quote-Arg $_ }) -join ' ')
$psi.UseShellExecute = $false
$psi.RedirectStandardOutput = $true
$psi.RedirectStandardError = $true
$psi.StandardOutputEncoding = [System.Text.Encoding]::UTF8
$psi.StandardErrorEncoding = [System.Text.Encoding]::UTF8

$server = New-Object System.Diagnostics.Process
$server.StartInfo = $psi

$url = $null
$browserProc = $null

try {
    [void]$server.Start()
    $stderrTask = $server.StandardError.ReadToEndAsync()
    $deadline = (Get-Date).AddSeconds(30)

    while (-not $url) {
        if ($server.HasExited) {
            $restOut = $server.StandardOutput.ReadToEnd()
            if ($restOut) { Write-Host $restOut }
            $errText = $stderrTask.Result
            if ($errText) { [Console]::Error.Write($errText) }
            exit $server.ExitCode
        }
        $lineTask = $server.StandardOutput.ReadLineAsync()
        while (-not $lineTask.IsCompleted) {
            if ((Get-Date) -gt $deadline) {
                throw "[cordis] 等待服务就绪超时（30s）"
            }
            Start-Sleep -Milliseconds 100
        }
        $line = $lineTask.Result
        if ($null -eq $line) {
            Start-Sleep -Milliseconds 100
            continue
        }
        Write-Host $line
        if ($line -match 'http://[^\s]+') {
            if ($line -match '网页控制台') {
                $url = $Matches[0]
            }
        }
    }

    $browserBin = Find-AppBrowser
    if ($browserBin) {
        $profileDir = if ($env:CORDIS_APP_PROFILE) { $env:CORDIS_APP_PROFILE } else { Join-Path $env:USERPROFILE ".cordis\app-profile" }
        $appSize = if ($env:CORDIS_APP_SIZE) { $env:CORDIS_APP_SIZE } else { "1280,820" }
        New-Item -ItemType Directory -Force -Path $profileDir | Out-Null
        [Console]::Error.WriteLine("[cordis] 启动独立窗口：$url（关闭窗口或按 Ctrl-C 退出）")
        $startAt = Get-Date
        $bArgs = @(
            "--app=$url",
            "--user-data-dir=$profileDir",
            "--window-size=$appSize",
            "--no-first-run",
            "--no-default-browser-check"
        )
        $browserProc = Start-Process -FilePath $browserBin -ArgumentList $bArgs -PassThru
        $browserProc.WaitForExit()
        $elapsed = ((Get-Date) - $startAt).TotalSeconds
        if ($elapsed -lt 2 -and -not $server.HasExited) {
            [Console]::Error.WriteLine("[cordis] 窗口已交给已有实例打开，按 Ctrl-C 停止后台服务")
            $server.WaitForExit()
        }
    } else {
        [Console]::Error.WriteLine("[cordis] 未检测到 Edge / Chrome，改用默认浏览器打开：$url（按 Ctrl-C 停止后台服务）")
        Start-Process $url
        $server.WaitForExit()
    }
} finally {
    if ($browserProc -and -not $browserProc.HasExited) {
        try { $browserProc.Kill() } catch {}
    }
    if ($server -and -not $server.HasExited) {
        try { $server.Kill() } catch {}
    }
}
EOF
}

build_macos_app() {
    local objc_src="$SCRIPT_DIR/macos/CordisWebView.m"
    if [ ! -f "$objc_src" ]; then
        note "跳过 Cordis.app：未找到 $objc_src"
        return 0
    fi
    if [ "$HOST_OS" != "macos" ] || ! command -v clang >/dev/null 2>&1; then
        note "跳过 Cordis.app（需要 macOS 与 clang）；bin/cordis app 将自动回退到 Chrome/Edge --app 模式"
        return 0
    fi

    local clang_arch
    case "$TARGET_ARCH" in
        arm64) clang_arch="arm64" ;;
        x64)   clang_arch="x86_64" ;;
        *)     note "跳过 Cordis.app：不支持的 macOS 架构 $TARGET_ARCH"; return 0 ;;
    esac

    local app_dir="$BUNDLE_DIR/Cordis.app"
    local contents="$app_dir/Contents"
    mkdir -p "$contents/MacOS" "$contents/Resources"

    note "编译 macOS 原生桌面壳 Cordis.app（${clang_arch}，系统 WKWebView）..."
    if ! clang -O2 -fobjc-arc -fno-modules \
        -arch "$clang_arch" \
        -mmacosx-version-min=11.0 \
        -framework Cocoa \
        -framework WebKit \
        "$objc_src" \
        -o "$contents/MacOS/Cordis"
    then
        note "警告：Cordis.app 编译失败，已移除；bin/cordis app 将回退到 Chrome/Edge --app 模式"
        rm -rf "$app_dir"
        return 0
    fi
    chmod +x "$contents/MacOS/Cordis"

    # 生成 macOS 圆角图标（1024x1024 透明边距 + 824x824 圆角矩形 + 投影），再转为全尺寸 cordis.icns
    local logo_png=""
    if [ -f "$REPO_ROOT/docs/docs/.vuepress/public/logo.png" ]; then
        logo_png="$REPO_ROOT/docs/docs/.vuepress/public/logo.png"
    elif [ -f "$REPO_ROOT/src/main/resources/web/vendor/logo.png" ]; then
        logo_png="$REPO_ROOT/src/main/resources/web/vendor/logo.png"
    fi
    local rounded_png="$contents/Resources/cordis.png"
    if [ -n "$logo_png" ]; then
        local icon_maker="$contents/MacOS/Cordis"
        local temp_maker=""
        if [ "$TARGET_ARCH" != "$HOST_ARCH" ]; then
            temp_maker=$(mktemp)
            if clang -O2 -fobjc-arc -fno-modules -framework Cocoa -framework WebKit \
                "$objc_src" -o "$temp_maker" >/dev/null 2>&1
            then
                icon_maker="$temp_maker"
            else
                rm -f "$temp_maker"
                temp_maker=""
            fi
        fi
        if ! "$icon_maker" --make-icon "$logo_png" "$rounded_png" >/dev/null 2>&1; then
            cp "$logo_png" "$rounded_png"
        fi
        if [ -n "$temp_maker" ]; then
            rm -f "$temp_maker"
        fi
    fi
    if [ -f "$rounded_png" ] && command -v sips >/dev/null 2>&1 && command -v iconutil >/dev/null 2>&1; then
        local icon_tmp iconset
        icon_tmp=$(mktemp -d)
        iconset="$icon_tmp/cordis.iconset"
        mkdir -p "$iconset"
        sips -z 16 16     "$rounded_png" --out "$iconset/icon_16x16.png" >/dev/null 2>&1
        sips -z 32 32     "$rounded_png" --out "$iconset/icon_16x16@2x.png" >/dev/null 2>&1
        sips -z 32 32     "$rounded_png" --out "$iconset/icon_32x32.png" >/dev/null 2>&1
        sips -z 64 64     "$rounded_png" --out "$iconset/icon_32x32@2x.png" >/dev/null 2>&1
        sips -z 128 128   "$rounded_png" --out "$iconset/icon_128x128.png" >/dev/null 2>&1
        sips -z 256 256   "$rounded_png" --out "$iconset/icon_128x128@2x.png" >/dev/null 2>&1
        sips -z 256 256   "$rounded_png" --out "$iconset/icon_256x256.png" >/dev/null 2>&1
        sips -z 512 512   "$rounded_png" --out "$iconset/icon_256x256@2x.png" >/dev/null 2>&1
        sips -z 512 512   "$rounded_png" --out "$iconset/icon_512x512.png" >/dev/null 2>&1
        sips -z 1024 1024 "$rounded_png" --out "$iconset/icon_512x512@2x.png" >/dev/null 2>&1
        iconutil -c icns "$iconset" -o "$contents/Resources/cordis.icns" >/dev/null 2>&1 || true
        rm -rf "$icon_tmp"
    fi

    cat > "$contents/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleName</key>
    <string>Cordis</string>
    <key>CFBundleDisplayName</key>
    <string>Cordis Agent</string>
    <key>CFBundleIdentifier</key>
    <string>io.github.yangziwen.cordis-java</string>
    <key>CFBundleVersion</key>
    <string>${VERSION}</string>
    <key>CFBundleShortVersionString</key>
    <string>${VERSION}</string>
    <key>CFBundleExecutable</key>
    <string>Cordis</string>
    <key>CFBundleIconFile</key>
    <string>cordis.icns</string>
    <key>CFBundlePackageType</key>
    <string>APPL</string>
    <key>LSMinimumSystemVersion</key>
    <string>11.0</string>
    <key>NSHighResolutionCapable</key>
    <true/>
    <key>NSAppTransportSecurity</key>
    <dict>
        <key>NSAllowsLocalNetworking</key>
        <true/>
    </dict>
</dict>
</plist>
EOF

    if command -v codesign >/dev/null 2>&1; then
        codesign --force --deep --sign - "$app_dir" >/dev/null 2>&1 || true
    fi
}

if [ "$TARGET_OS" = "windows" ]; then
    write_windows_launcher
else
    write_posix_launcher
    if [ "$TARGET_OS" = "macos" ]; then
        build_macos_app
    fi
fi

# ---------- 8. 生成示例配置与使用说明 ----------

cat > "$BUNDLE_DIR/cordis.config.example" <<'EOF'
# 复制本文件为同目录下的 cordis.config 即可被启动脚本自动读取。
# 命令行参数优先级高于本文件；临时忽略本文件可加 --no-config。

# port = 8787                    # 不设则由启动脚本自动在 8000-9000 之间探测可用端口
bind = 127.0.0.1
root = ./agent-workspace
# memory = ~/.cordis/memory.db   # 不设则按工作区隔离在 ~/.cordis/workspaces/<目录>-<hash>/memory.db
model = deepseek-flash
# base-url = https://api.deepseek.com
# max-steps = 64
# max-tokens = 50000

# 网络与浏览器（推荐纯 CDP 引擎，直接复用本机 Chrome / Edge，无需安装 node）
# allow-host = *
# enable-http = true
# enable-cdp = true
# cdp-remote = http://127.0.0.1:9222

# 写入与命令执行（默认全部关闭）
# allow-write = true
# allow-exec = python
# exec-timeout = 60000
# exec-approve = true

# 上下文压缩（默认保前 3 轮 + 最近 10 轮，满 30 轮或 150000 字符触发 AI 摘要）
# compact-keep-head = 3
# compact-keep-tail = 10
# compact-trigger-turns = 30
# compact-trigger-chars = 150000
# no-compact = false

debug = false
EOF

if [ "$TARGET_OS" = "windows" ]; then
    cat > "$BUNDLE_DIR/README-DIST.txt" <<EOF
cordis-java ${VERSION} (${TARGET_ID}) 免安装绿色包
====================================================

本包已内置裁剪后的 Java 运行时（runtime\），目标 Windows 机器无需安装 Java。

1. 设置 API Key 并启动（独立桌面窗 / 服务端）

   PowerShell：
     \$env:CORDIS_JAVA_API_KEY = "<你的 API Key>"
     # 以下两项可选（默认 https://api.deepseek.com 与 deepseek-flash）：
     # \$env:CORDIS_JAVA_BASE_URL = "https://api.deepseek.com"
     # \$env:CORDIS_JAVA_MODEL = "deepseek-flash"

     # 方式 A：无地址栏独立桌面窗口（自动探测 8000-9000 可用端口，调本机 Edge/Chrome --app 模式，关窗自动停服）
     .\bin\cordis.bat app --enable-cdp --allow-host '*' --allow-write --enable-http

     # 方式 B：仅启动后台服务（自动探测 8000-9000 可用端口，实际地址见控制台输出）
     .\bin\cordis.bat server --enable-cdp --allow-host '*' --allow-write --enable-http

   CMD：
     set CORDIS_JAVA_API_KEY=<你的 API Key>
     bin\cordis.bat app --enable-cdp --allow-host "*" --allow-write --enable-http

2. 启动命令行客户端
   .\bin\cordis.bat cli

3. 使用配置文件（推荐）
   将 cordis.config.example 复制为 cordis.config 并按需修改，
   之后只需执行：.\bin\cordis.bat app  （或 .\bin\cordis.bat server）

4. 查看版本
   .\bin\cordis.bat --version
EOF
else
    cat > "$BUNDLE_DIR/README-DIST.txt" <<EOF
cordis-java ${VERSION} (${TARGET_ID}) 免安装绿色包
====================================================

本包已内置裁剪后的 Java 运行时（runtime/），无需在目标机器上安装 Java。

1. 快速启动（独立桌面窗 / 服务端）
   export CORDIS_JAVA_API_KEY=<你的 API Key>
   # 以下两项可选（默认 https://api.deepseek.com 与 deepseek-flash）：
   # export CORDIS_JAVA_BASE_URL=https://api.deepseek.com
   # export CORDIS_JAVA_MODEL=deepseek-flash

   # 方式 A：直接双击根目录的 Cordis.app（macOS），或命令行启动独立桌面窗口
   #         双击 Cordis.app 时默认开启：8000-9000 自动选端口、工作区写入、HTTP、CDP、全量域名（*）、
   #         python3/python 执行（网页人审）；也可在同目录 cordis.config 中按项覆盖
   ./bin/cordis app --root ~/agent-ws --enable-cdp --allow-host '*' --enable-http --allow-write --allow-exec python3 --exec-approve

   # 方式 B：仅启动后台服务（自动探测 8000-9000 可用端口，实际地址见控制台输出）
   ./bin/cordis server --root ~/agent-ws --enable-cdp --allow-host '*'

2. 启动命令行客户端
   ./bin/cordis cli

3. 常用配置（可选）
   cp cordis.config.example cordis.config   # 按需修改后直接 ./bin/cordis app 或 ./bin/cordis server

4. 全局命令（可选）
   ln -s "\$(pwd)/bin/cordis" /usr/local/bin/cordis
   cordis --version

5. 关于浏览器
   - 加 --enable-cdp 即可直连本机 Chrome / Chromium / Edge（无需 node），或用 --cdp-remote 连接外部浏览器。
EOF
fi

# ---------- 9. 打包压缩归档 ----------

DIR_SIZE=$(du -sh "$BUNDLE_DIR" | awk '{print $1}')
note "绿色目录已生成：${BUNDLE_DIR}（${DIR_SIZE}）"

if [ "$NO_ARCHIVE" -eq 0 ]; then
    rm -f "$ARCHIVE_PATH"
    if [ "$TARGET_OS" = "windows" ]; then
        command -v zip >/dev/null 2>&1 || fail "打包 Windows .zip 需要本机有 zip 命令（可加 --no-archive 跳过压缩）"
        (cd "$OUT_DIR" && zip -rq "$(basename "$ARCHIVE_PATH")" "$BUNDLE_NAME")
    else
        (cd "$OUT_DIR" && tar -czf "$(basename "$ARCHIVE_PATH")" "$BUNDLE_NAME")
    fi
    ARC_SIZE=$(du -sh "$ARCHIVE_PATH" | awk '{print $1}')
    note "压缩包已生成：${ARCHIVE_PATH}（${ARC_SIZE}）"
fi

if [ "$TARGET_OS" = "windows" ]; then
    note "完成。将压缩包拷到 Windows 解压后运行：.\\bin\\cordis.bat --version"
else
    note "完成。可直接运行：\"$BUNDLE_DIR/bin/cordis\" --version"
fi
