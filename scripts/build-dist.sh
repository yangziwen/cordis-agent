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
#   jdk.zipfs        — jar:// FileSystemProvider（Playwright 从 fat jar 释放驱动脚本必需）
BASE_MODULES="java.base,java.logging,java.sql,jdk.httpserver,jdk.crypto.ec,jdk.unsupported,jdk.charsets,jdk.zipfs"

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
    printf 'cordis-java %s (%s)\n' "@@CORDIS_VERSION@@" "@@TARGET_ID@@"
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
            port|bind|model|base-url|max-steps|max-tokens|exec-timeout|compact-keep-head|compact-keep-tail|compact-trigger-turns|compact-trigger-chars)
                CONFIG_ARGS+=("--$key" "$value")
                ;;
            root|memory|skills)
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
            allow-write|debug|enable-http|enable-browser|browser-headful|enable-cdp|cdp-headful|exec-approve|no-compact)
                if is_true "$value"; then
                    CONFIG_ARGS+=("--$key")
                elif ! is_false "$value"; then
                    note "配置第 $number 行 $key 的值「${value}」不是布尔量，已按 false 处理"
                fi
                ;;
            *)
                note "配置第 $number 行是未知配置项「${key}」，已忽略"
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
    note "配置：${CONFIG_USED}（${#CONFIG_ARGS[@]} 个参数，命令行优先）"
fi

if [ "$NEED_NODE" -eq 1 ]; then
    if NODE=$(pick_node); then
        export PLAYWRIGHT_NODEJS_PATH="$NODE"
        if [ -n "${CORDIS_VERBOSE:-}" ]; then
            note "node: ${NODE}（$(node_major "$NODE").x）"
        fi
    else
        BUNDLE=$(ls "$DIST_HOME"/lib/driver-bundle-*.jar 2>/dev/null | head -1 || true)
        if [ -n "$BUNDLE" ]; then
            note "未找到 node，退回 driver-bundle classpath 方式（首次解压约 9s）"
            exec "$JAVA_BIN" ${JVM_EXTRA[@]+"${JVM_EXTRA[@]}"} ${JAVA_OPTS:-} \
                -cp "$JAR:$BUNDLE" cordis.app.Launcher ${RUN_ARGS[@]+"${RUN_ARGS[@]}"}
        fi
        fail "启用 --enable-browser 需要 node >= ${MIN_NODE_MAJOR}；改用 --enable-cdp 可直接复用本机 Chrome 无需 node"
    fi
fi

exec "$JAVA_BIN" ${JVM_EXTRA[@]+"${JVM_EXTRA[@]}"} ${JAVA_OPTS:-} \
    -jar "$JAR" ${RUN_ARGS[@]+"${RUN_ARGS[@]}"}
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
setlocal EnableExtensions EnableDelayedExpansion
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

set "SUBCOMMAND="
set "CONFIG_FILE=%CORDIS_CONFIG%"
set "USE_CONFIG=1"
set "REST_ARGS="
set "NEED_CONFIG_VAL=0"

:parse_args
if "%~1"=="" goto :after_parse
if "%NEED_CONFIG_VAL%"=="1" (
    set "CONFIG_FILE=%~1"
    set "NEED_CONFIG_VAL=0"
    shift
    goto :parse_args
)
if /I "%~1"=="--no-config" (
    set "USE_CONFIG=0"
    shift
    goto :parse_args
)
if /I "%~1"=="--config" (
    set "NEED_CONFIG_VAL=1"
    shift
    goto :parse_args
)
if /I "%~1"=="-c" (
    set "NEED_CONFIG_VAL=1"
    shift
    goto :parse_args
)
if not defined SUBCOMMAND (
    set "SUBCOMMAND=%~1"
) else (
    set "REST_ARGS=!REST_ARGS! "%~1""
)
shift
goto :parse_args

:after_parse
set "CONFIG_ARGS="
if /I "%SUBCOMMAND%"=="server" if "%USE_CONFIG%"=="1" (
    if not defined CONFIG_FILE (
        if exist "%DIST_HOME%\cordis.config" (
            set "CONFIG_FILE=%DIST_HOME%\cordis.config"
        ) else if exist ".\cordis.config" (
            set "CONFIG_FILE=.\cordis.config"
        )
    )
    if defined CONFIG_FILE (
        if not exist "!CONFIG_FILE!" (
            echo [cordis] 配置文件不存在：!CONFIG_FILE! 1>&2
            exit /b 1
        )
        for /f "usebackq tokens=1,* delims==" %%A in ("!CONFIG_FILE!") do (
            call :apply_cfg_line "%%~A" "%%~B"
        )
    )
)

"%JAVA_BIN%" %JVM_EXTRA% %JAVA_OPTS% -jar "%JAR%" %SUBCOMMAND% %CONFIG_ARGS% %REST_ARGS%
exit /b %ERRORLEVEL%

:show_version
echo cordis-java @@CORDIS_VERSION@@ (@@TARGET_ID@@)
"%JAVA_BIN%" -version
exit /b 0

:apply_cfg_line
set "K=%~1"
set "V=%~2"
for /f "tokens=* delims= " %%X in ("!K!") do set "K=%%X"
if "!K!"=="" exit /b 0
if "!K:~0,1!"=="#" exit /b 0
:trim_k_end
if "!K:~-1!"==" " set "K=!K:~0,-1!" & goto :trim_k_end
for /f "tokens=* delims= " %%Y in ("!V!") do set "V=%%Y"
:trim_v_end
if defined V if "!V:~-1!"==" " set "V=!V:~0,-1!" & goto :trim_v_end

for %%P in (port bind root memory skills model base-url max-steps max-tokens exec-timeout browser-channel cdp-chrome cdp-remote compact-keep-head compact-keep-tail compact-trigger-turns compact-trigger-chars) do (
    if /I "!K!"=="%%P" (
        set "CONFIG_ARGS=!CONFIG_ARGS! --%%P "!V!""
        exit /b 0
    )
)
for %%M in (allow-host allow-exec) do (
    if /I "!K!"=="%%M" (
        set "LIST=!V:,= !"
        for %%I in (!LIST!) do (
            set "CONFIG_ARGS=!CONFIG_ARGS! --%%M "%%~I""
        )
        exit /b 0
    )
)
for %%B in (allow-write debug enable-http enable-browser browser-headful enable-cdp cdp-headful exec-approve no-compact) do (
    if /I "!K!"=="%%B" (
        if /I "!V!"=="true" set "CONFIG_ARGS=!CONFIG_ARGS! --%%B"
        if /I "!V!"=="1" set "CONFIG_ARGS=!CONFIG_ARGS! --%%B"
        if /I "!V!"=="yes" set "CONFIG_ARGS=!CONFIG_ARGS! --%%B"
        if /I "!V!"=="on" set "CONFIG_ARGS=!CONFIG_ARGS! --%%B"
        exit /b 0
    )
)
exit /b 0
EOF
    sed "s/@@CORDIS_VERSION@@/${VERSION}/g; s/@@TARGET_ID@@/${TARGET_ID}/g; s|@@WIN_NATIVE_FLAG@@|${native_flag}|g" \
        "$BUNDLE_DIR/bin/cordis.bat" > "$BUNDLE_DIR/bin/cordis.bat.tmp"
    mv "$BUNDLE_DIR/bin/cordis.bat.tmp" "$BUNDLE_DIR/bin/cordis.bat"
}

if [ "$TARGET_OS" = "windows" ]; then
    write_windows_launcher
else
    write_posix_launcher
fi

# ---------- 8. 生成示例配置与使用说明 ----------

cat > "$BUNDLE_DIR/cordis.config.example" <<'EOF'
# 复制本文件为同目录下的 cordis.config 即可被启动脚本自动读取。
# 命令行参数优先级高于本文件；临时忽略本文件可加 --no-config。

port = 8787
bind = 127.0.0.1
root = ./agent-workspace
# memory = ~/.cordis/memory.db   # 不设则按工作区隔离在 ~/.cordis/workspaces/<目录>-<hash>/memory.db
model = deepseek-flash
# base-url = https://api.deepseek.com
# max-steps = 32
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

1. 设置 API Key 并启动服务

   PowerShell：
     \$env:CORDIS_JAVA_APP_ID = "<你的 API Key>"
     # 以下两项可选（默认 https://api.deepseek.com 与 deepseek-flash）：
     # \$env:CORDIS_JAVA_BASE_URL = "https://api.deepseek.com"
     # \$env:CORDIS_JAVA_MODEL = "deepseek-flash"
     .\bin\cordis.bat server --enable-cdp --allow-host '*' --allow-write --enable-http

   CMD：
     set CORDIS_JAVA_APP_ID=<你的 API Key>
     bin\cordis.bat server --enable-cdp --allow-host "*" --allow-write --enable-http

   启动后打开浏览器访问：http://127.0.0.1:8787/

2. 启动命令行客户端
   .\bin\cordis.bat cli

3. 使用配置文件（推荐）
   将 cordis.config.example 复制为 cordis.config 并按需修改，
   之后只需执行：.\bin\cordis.bat server

4. 查看版本
   .\bin\cordis.bat --version
EOF
else
    cat > "$BUNDLE_DIR/README-DIST.txt" <<EOF
cordis-java ${VERSION} (${TARGET_ID}) 免安装绿色包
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
