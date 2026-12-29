package com.lumina.models.client;

import com.lumina.models.config.ModelConfig;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Comparator;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;

/**
 * 客户端文件级 Blob 缓存池（config/lumina_models/blobs/<sha256>）与配方拼装器。
 * - 仅下载本地缺失的差异文件（如仅改脚本时跳过全部贴图/音频/几何）；
 * - 下载附加 ?v= 防缓存参数并支持 3 次指数退避重试（1s -> 2s -> 4s），消除 CDN 刚发布时的时延抖动；
 * - 拼装到 config/lumina_models/cache/recipe_<hash>/ 时优先使用硬链接（零额外磁盘占用）。
 */
public final class BlobCacheManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaModelsClient");
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();

    private static final Map<String, Object> BLOB_LOCKS = new ConcurrentHashMap<>();
    private static final Map<String, Object> RECIPE_LOCKS = new ConcurrentHashMap<>();

    private BlobCacheManager() {}

    public static Path blobsRoot() {
        return FabricLoader.getInstance().getConfigDir().resolve("lumina_models").resolve("blobs");
    }

    public static ModelCacheManager.DownloadResult ensureRecipeAssembled(
        String recipeHash, String blobBaseUrl, Map<String, String> files) throws Exception {
        String safeHash = recipeHash.toLowerCase(Locale.ROOT);
        String shortHash = safeHash.length() > 16 ? safeHash.substring(0, 16) : safeHash;
        Object lock = RECIPE_LOCKS.computeIfAbsent(shortHash, k -> new Object());
        synchronized (lock) {
            Files.createDirectories(ModelCacheManager.cacheRoot());
            Path lockFile = ModelCacheManager.cacheRoot().resolve(".recipe_" + shortHash + ".lock");
            try (FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = ch.lock()) {
                Path targetDir = ModelCacheManager.cacheRoot().resolve("recipe_" + shortHash);
                Path doneMarker = targetDir.resolve(".lumina-recipe-ok");
                if (Files.isRegularFile(doneMarker) && Files.exists(targetDir.resolve("avatar.json"))) {
                    return new ModelCacheManager.DownloadResult(targetDir, false);
                }

                // 1. 按需下载所有缺失的 Blob
                Files.createDirectories(blobsRoot());
                int downloaded = 0;
                for (String hash : new java.util.LinkedHashSet<>(files.values())) {
                    if (ensureBlob(hash.toLowerCase(Locale.ROOT), blobBaseUrl)) {
                        downloaded++;
                    }
                }

                // 2. 拼装到进程独立临时目录后再原子切换（avatar.json 使用独立副本以便加 [lumina] 标识而不污染 Blob）
                String tmpSuffix = ProcessHandle.current().pid() + "_" + UUID.randomUUID().toString().substring(0, 6);
                Path tmpDir = ModelCacheManager.cacheRoot().resolve(".recipe_" + shortHash + "." + tmpSuffix + ".tmp");
                deleteRecursively(tmpDir);
                Files.createDirectories(tmpDir);
                try {
                    for (Map.Entry<String, String> e : files.entrySet()) {
                        String rel = e.getKey().replace('\\', '/');
                        if (rel.startsWith("/") || rel.contains("../") || rel.equals("..") || rel.contains(":")) continue;
                        Path blobFile = blobsRoot().resolve(e.getValue().toLowerCase(Locale.ROOT));
                        Path out = tmpDir.resolve(rel).normalize();
                        if (!out.startsWith(tmpDir)) continue;
                        Files.createDirectories(out.getParent());
                        if ("avatar.json".equals(rel)) {
                            Files.copy(blobFile, out, StandardCopyOption.REPLACE_EXISTING);
                        } else {
                            try {
                                Files.createLink(out, blobFile);
                            } catch (Throwable linkFailed) {
                                Files.copy(blobFile, out, StandardCopyOption.REPLACE_EXISTING);
                            }
                        }
                    }
                    Path avatarJson = tmpDir.resolve("avatar.json");
                    if (!Files.exists(avatarJson)) {
                        throw new IllegalStateException("拼装后的模型缺少 avatar.json");
                    }
                    ModelCacheManager.tagCachedAvatarDescription(avatarJson);
                    Files.writeString(tmpDir.resolve(".lumina-recipe-ok"), safeHash);
                } catch (Exception e) {
                    deleteRecursively(tmpDir);
                    throw e;
                }

                FiguraBridge.resetWatchKeys();
                deleteRecursively(targetDir);
                try {
                    Files.move(tmpDir, targetDir, StandardCopyOption.ATOMIC_MOVE);
                } catch (Exception moveFailed) {
                    Files.move(tmpDir, targetDir, StandardCopyOption.REPLACE_EXISTING);
                }

                LOGGER.info("[LuminaModels] Assembled recipe {} ({} files, {} new blob(s) downloaded)",
                    shortHash, files.size(), downloaded);
                return new ModelCacheManager.DownloadResult(targetDir, true);
            }
        }
    }

    private static boolean ensureBlob(String sha256, String blobBaseUrl) throws Exception {
        Path blobFile = blobsRoot().resolve(sha256);
        if (Files.isRegularFile(blobFile)) return false;

        Object lock = BLOB_LOCKS.computeIfAbsent(sha256, k -> new Object());
        synchronized (lock) {
            Path lockFile = blobsRoot().resolve("." + sha256 + ".lock");
            try (FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = ch.lock()) {
                if (Files.isRegularFile(blobFile)) return false;
                String base = blobBaseUrl.endsWith("/") ? blobBaseUrl.substring(0, blobBaseUrl.length() - 1) : blobBaseUrl;
                String url = base + "/" + sha256 + ".gz?v=" + sha256.substring(0, Math.min(8, sha256.length()));

                Exception lastErr = null;
                int[] backoffMs = {1000, 2000, 4000};
                for (int attempt = 0; attempt < 3; attempt++) {
                    try {
                        byte[] raw = downloadAndVerifyBlob(url, sha256);
                        String tmpSuffix = ProcessHandle.current().pid() + "_" + UUID.randomUUID().toString().substring(0, 6);
                        Path tmp = blobsRoot().resolve("." + sha256 + "." + tmpSuffix + ".tmp");
                        Files.write(tmp, raw);
                        Files.move(tmp, blobFile, StandardCopyOption.REPLACE_EXISTING);
                        return true;
                    } catch (Exception e) {
                        lastErr = e;
                        LOGGER.warn("[LuminaModels] Blob {} fetch attempt #{} failed: {}",
                            sha256.substring(0, 8), attempt + 1, e.toString());
                        if (attempt < 2) {
                            try {
                                Thread.sleep(backoffMs[attempt]);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                throw ie;
                            }
                        }
                    }
                }
                throw lastErr != null ? lastErr : new IOException("下载 Blob 失败: " + sha256);
            }
        }
    }

    private static byte[] downloadAndVerifyBlob(String url, String expectedSha256) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(30))
            .GET()
            .build();
        HttpResponse<byte[]> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("HTTP " + resp.statusCode() + " from " + url);
        }
        String ct = resp.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
        if (ct.contains("text/html")) {
            throw new IllegalStateException("CDN 返回 HTML 而非 Blob: " + url);
        }
        byte[] raw;
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(resp.body()));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = gis.read(buf)) > 0) out.write(buf, 0, n);
            raw = out.toByteArray();
        }
        String actual = ModelConfig.sha256Hex(raw).toLowerCase(Locale.ROOT);
        if (!expectedSha256.equals(actual)) {
            throw new IllegalStateException("Blob SHA-256 校验失败: expected="
                + expectedSha256.substring(0, 8) + ", actual=" + actual.substring(0, 8));
        }
        return raw;
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        }
    }
}
