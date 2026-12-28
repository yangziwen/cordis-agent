package cordis.app;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cordis.fs.ApprovalGate;

/**
 * SQLite 记忆库的落盘路径策略与写删防误删硬保护（包内私有）。
 *
 * <p>路径解析规则：
 * <ol>
 *   <li>显式传了 {@code --memory} / {@code Config.memory} / {@code CORDIS_JAVA_MEMORY} → 直接使用；</li>
 *   <li>未显式指定但工作区内已存在老库 {@code <root>/memory.db} → 自动沿用，避免升级后丢历史；</li>
 *   <li>否则按工作区真实路径计算 {@code ~/.cordis/workspaces/<目录名>-<8位hash>/memory.db}，
 *       物理脱离工作区沙箱，防止模型或脚本误删。</li>
 * </ol>
 */
final class MemoryStorePolicy {

    private static final Logger LOG = LoggerFactory.getLogger(AgentServer.class);

    private MemoryStorePolicy() {
    }

    static final class Resolution {

        final Path path;

        final boolean legacyInWorkspace;

        Resolution(Path path, boolean legacyInWorkspace) {
            this.path = path;
            this.legacyInWorkspace = legacyInWorkspace;
        }

    }

    /** 解析最终记忆库路径并确保父目录存在 */
    static Resolution resolve(Path realRoot, Path configured) throws IOException {
        Path resolved;
        boolean legacy;
        if (configured != null) {
            resolved = configured.toAbsolutePath().normalize();
            legacy = false;
        } else {
            Path legacyPath = realRoot.resolve("memory.db");
            if (Files.exists(legacyPath)) {
                resolved = legacyPath;
                legacy = true;
                LOG.info("reusing legacy workspace memory.db at {} (move to {} or pass --memory"
                        + " to keep memory outside workspace)",
                        legacyPath, defaultExternalPath(realRoot));
            } else {
                resolved = defaultExternalPath(realRoot);
                legacy = false;
            }
        }
        Path parent = resolved.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        return new Resolution(canonicalPath(resolved), legacy);
    }

    /** 计算默认外部记忆库路径：{@code ~/.cordis/workspaces/<sanitizedName>-<sha256前8位>/memory.db} */
    static Path defaultExternalPath(Path realRoot) {
        Path home = Paths.get(System.getProperty("user.home", ".")).toAbsolutePath().normalize();
        return home.resolve(".cordis")
                .resolve("workspaces")
                .resolve(workspaceKey(realRoot))
                .resolve("memory.db");
    }

    /**
     * 兜底防线：无论是否开启 {@code --allow-write} 或注入自定义关口，一律禁止文件工具
     * 写入、编辑或删除当前记忆库及其 SQLite 附属文件（{@code -wal/-shm/-journal}）。
     */
    static ApprovalGate protectMemory(final ApprovalGate delegate, Path resolvedMemoryPath) {
        if (resolvedMemoryPath == null) {
            return delegate;
        }
        final Set<Path> guarded = new HashSet<Path>();
        Path base = canonicalPath(resolvedMemoryPath);
        guarded.add(base);
        String name = base.getFileName().toString();
        guarded.add(base.resolveSibling(name + "-wal"));
        guarded.add(base.resolveSibling(name + "-shm"));
        guarded.add(base.resolveSibling(name + "-journal"));
        return request -> {
            if (request != null && request.path != null) {
                Path target = canonicalPath(Paths.get(request.path));
                if (guarded.contains(target)) {
                    LOG.warn("blocked {} on protected memory database: {}",
                            request.action, request.path);
                    return false;
                }
            }
            return delegate.approve(request);
        };
    }

    private static String workspaceKey(Path realRoot) {
        Path fileName = realRoot.getFileName();
        String rawName = fileName == null ? "" : fileName.toString();
        String safe = rawName.replaceAll("[^a-zA-Z0-9._-]", "_");
        while (safe.startsWith("_")) {
            safe = safe.substring(1);
        }
        while (safe.endsWith("_")) {
            safe = safe.substring(0, safe.length() - 1);
        }
        if (safe.isEmpty()) {
            safe = "workspace";
        }
        if (safe.length() > 32) {
            safe = safe.substring(0, 32);
        }
        return safe + "-" + shortSha256(realRoot.toString());
    }

    private static String shortSha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                int b = digest[i] & 0xff;
                if (b < 0x10) {
                    hex.append('0');
                }
                hex.append(Integer.toHexString(b));
            }
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }

    /** 规范化目标文件路径：若父目录存在则按其真实路径解析，与 FileSystemService 沙箱口径一致 */
    private static Path canonicalPath(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        if (parent != null && Files.exists(parent)) {
            try {
                return parent.toRealPath().resolve(normalized.getFileName());
            } catch (IOException ignored) {
                // 退回词法路径
            }
        }
        return normalized;
    }

}
