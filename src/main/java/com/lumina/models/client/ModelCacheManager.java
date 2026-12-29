package com.lumina.models.client;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lumina.models.config.ModelConfig;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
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
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 客户端托管模型下载与隔离缓存管理。
 * - 托管缓存目录位于 config/lumina_models/cache/<modelId>，与玩家本地开发目录 figura/avatars/<modelId> 彻底隔离；
 * - 优先依据服务端随包下发的 sha256 精确判断是否命中缓存，无需多余 HTTP HEAD；
 * - 按 modelId 互斥加锁，先下载校验解压到临时目录，校验根目录 avatar.json 与 Zip Bomb 上限后再原子替换。
 */
public final class ModelCacheManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaModelsClient");
    private static final long MAX_UNCOMPRESSED_BYTES = 64L * 1024L * 1024L;
    private static final int MAX_ZIP_ENTRIES = 20000;

    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();

    private static final Map<String, Object> DOWNLOAD_LOCKS = new ConcurrentHashMap<>();

    public record DownloadResult(Path dir, boolean updated) {}

    private ModelCacheManager() {}

    public static Path cacheRoot() {
        return FabricLoader.getInstance().getConfigDir().resolve("lumina_models").resolve("cache");
    }

    public static DownloadResult ensureModelDownloaded(String modelId, String url, String expectedSha256) throws Exception {
        if (!ModelConfig.isValidModelId(modelId)) {
            throw new IllegalArgumentException("非法 modelId: " + modelId);
        }
        Object lock = DOWNLOAD_LOCKS.computeIfAbsent(modelId, k -> new Object());
        synchronized (lock) {
            Path root = cacheRoot();
            Files.createDirectories(root);
            Path lockFile = root.resolve("." + modelId + ".lock");
            try (FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = ch.lock()) {
                return ensureLocked(modelId, url, expectedSha256 == null ? "" : expectedSha256.trim().toLowerCase(Locale.ROOT));
            }
        }
    }

    /** 给服务端托管缓存目录下的 avatar.json 描述开头加上 [lumina] 醒目标识（不影响源文件与 Blob）。 */
    public static void tagCachedAvatarDescription(Path avatarJsonPath) {
        if (avatarJsonPath == null || !Files.isRegularFile(avatarJsonPath)) return;
        try {
            String raw = Files.readString(avatarJsonPath, StandardCharsets.UTF_8);
            JsonObject obj = JsonParser.parseString(raw).getAsJsonObject();
            String desc = obj.has("description") && !obj.get("description").isJsonNull()
                ? obj.get("description").getAsString()
                : "";
            if (!desc.startsWith("[lumina]")) {
                obj.addProperty("description", desc.isEmpty() ? "[lumina]" : "[lumina] " + desc);
                Files.writeString(avatarJsonPath,
                    new GsonBuilder().setPrettyPrinting().create().toJson(obj),
                    StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) {
        }
    }

    private static DownloadResult ensureLocked(String modelId, String url, String expectedSha256) throws Exception {
        Path root = cacheRoot();
        Files.createDirectories(root);
        Path targetDir = root.resolve(modelId);
        Path shaMarker = targetDir.resolve(".lumina-sha256");
        Path legacyMarker = targetDir.resolve(".lumina-meta");

        boolean hasModel = Files.isDirectory(targetDir) && Files.exists(targetDir.resolve("avatar.json"));
        boolean useSha = expectedSha256.length() == 64;

        String remoteLegacyTag = null;
        if (useSha) {
            String localSha = Files.exists(shaMarker)
                ? Files.readString(shaMarker, StandardCharsets.UTF_8).trim().toLowerCase(Locale.ROOT)
                : "";
            if (hasModel && expectedSha256.equals(localSha)) {
                return new DownloadResult(targetDir, false);
            }
        } else {
            // 服务端尚未拿到 sha256 时回退到 HTTP HEAD Content-Length:Last-Modified
            remoteLegacyTag = remoteTag(url);
            String localTag = Files.exists(legacyMarker)
                ? Files.readString(legacyMarker, StandardCharsets.UTF_8).trim()
                : null;
            if (hasModel && (remoteLegacyTag == null || remoteLegacyTag.equals(localTag))) {
                return new DownloadResult(targetDir, false);
            }
        }

        String tmpSuffix = ProcessHandle.current().pid() + "_" + UUID.randomUUID().toString().substring(0, 6);
        Path tmpDir = root.resolve("." + modelId + "." + tmpSuffix + ".download");
        deleteRecursively(tmpDir);
        Files.createDirectories(tmpDir);
        String actualSha;
        try {
            byte[] zipBytes = downloadZipBytes(url);
            actualSha = ModelConfig.sha256Hex(zipBytes).toLowerCase(Locale.ROOT);
            if (useSha && !expectedSha256.equals(actualSha)) {
                throw new IllegalStateException("模型包 SHA-256 校验不匹配 (expected="
                    + expectedSha256.substring(0, 8) + ", actual=" + actualSha.substring(0, 8) + ")");
            }
            extractZipBytes(zipBytes, tmpDir);
            if (!Files.exists(tmpDir.resolve("avatar.json"))) {
                throw new IllegalStateException("压缩包根目录缺少 avatar.json");
            }
            tagCachedAvatarDescription(tmpDir.resolve("avatar.json"));
        } catch (Exception e) {
            deleteRecursively(tmpDir);
            if (hasModel) {
                LOGGER.warn("[LuminaModels] 更新模型 {} 失败，保留本地缓存副本: {}", modelId, e.toString());
                return new DownloadResult(targetDir, false);
            }
            throw e;
        }

        // 释放 Figura 的目录 WatchService 句柄，避免 Windows 下 move 报目录被占用
        FiguraBridge.resetWatchKeys();

        boolean movedOld = false;
        if (hasModel) {
            Path backup = root.resolve(targetDir.getFileName() + ".lumina-bak");
            try {
                deleteRecursively(backup);
                Files.move(targetDir, backup, StandardCopyOption.REPLACE_EXISTING);
                movedOld = true;
            } catch (Exception e) {
                LOGGER.warn("[LuminaModels] 备份旧缓存 {} 失败，改用安全原地覆盖: {}", modelId, e.toString());
            }
        }

        if (movedOld || !hasModel) {
            deleteRecursively(targetDir);
            try {
                Files.move(tmpDir, targetDir, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception moveFailed) {
                copyDirectory(tmpDir, targetDir);
                deleteRecursively(tmpDir);
            }
        } else {
            copyDirectory(tmpDir, targetDir);
            deleteRecursively(tmpDir);
        }

        Files.writeString(shaMarker, actualSha, StandardCharsets.UTF_8);
        if (remoteLegacyTag != null) {
            Files.writeString(legacyMarker, remoteLegacyTag, StandardCharsets.UTF_8);
        }
        LOGGER.info("[LuminaModels] Downloaded and cached model {} to {} (sha256={})",
            modelId, targetDir, actualSha.substring(0, 8));
        return new DownloadResult(targetDir, true);
    }

    private static byte[] downloadZipBytes(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(30))
            .GET()
            .build();
        HttpResponse<byte[]> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("HTTP " + resp.statusCode() + " from " + url);
        }
        String contentType = resp.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
        if (contentType.contains("text/html") || contentType.startsWith("text/")) {
            throw new IllegalStateException("服务端返回的是网页而不是模型包（多半是 404 页面）: " + contentType);
        }
        byte[] body = resp.body();
        if (body == null || body.length == 0) {
            throw new IllegalStateException("下载的模型包为空");
        }
        return body;
    }

    private static void extractZipBytes(byte[] zipBytes, Path targetDir) throws IOException {
        int count = 0;
        long totalUncompressed = 0;
        byte[] buf = new byte[8192];

        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            boolean any = false;
            while ((entry = zis.getNextEntry()) != null) {
                any = true;
                if (++count > MAX_ZIP_ENTRIES) {
                    throw new IllegalStateException("压缩包文件数量超过上限 (" + MAX_ZIP_ENTRIES + ")");
                }
                String name = entry.getName().replace('\\', '/');
                if (name.startsWith("/") || name.contains("../") || name.equals("..") || name.contains(":")) {
                    throw new IllegalStateException("压缩包包含非法路径: " + name);
                }
                Path out = targetDir.resolve(name).normalize();
                if (!out.startsWith(targetDir)) continue;
                if (entry.isDirectory()) {
                    Files.createDirectories(out);
                } else {
                    Files.createDirectories(out.getParent());
                    try (OutputStream os = Files.newOutputStream(out)) {
                        int n;
                        while ((n = zis.read(buf)) > 0) {
                            totalUncompressed += n;
                            if (totalUncompressed > MAX_UNCOMPRESSED_BYTES) {
                                throw new IllegalStateException("压缩包解压体积超过上限 ("
                                    + (MAX_UNCOMPRESSED_BYTES / 1024 / 1024) + " MB)");
                            }
                            os.write(buf, 0, n);
                        }
                    }
                }
            }
            if (!any) {
                throw new IllegalStateException("不是有效的 zip（可能是 404 页面）");
            }
        }
    }

    private static String remoteTag(String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                .build();
            HttpResponse<Void> resp = HTTP.send(req, HttpResponse.BodyHandlers.discarding());
            if (resp.statusCode() != 200) return null;
            String contentType = resp.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
            if (contentType.contains("text/html") || contentType.startsWith("text/")) return null;
            String length = resp.headers().firstValue("Content-Length").orElse("?");
            if ("0".equals(length)) return null;
            String modified = resp.headers().firstValue("Last-Modified").orElse("?");
            return length + ":" + modified;
        } catch (Exception e) {
            LOGGER.warn("[LuminaModels] HEAD {} failed: {}", url, e.toString());
            return null;
        }
    }

    private static void copyDirectory(Path from, Path to) throws IOException {
        Files.createDirectories(to);
        try (var walk = Files.walk(from)) {
            for (Path path : (Iterable<Path>) walk::iterator) {
                Path dest = to.resolve(from.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(dest);
                } else {
                    Files.createDirectories(dest.getParent());
                    Files.copy(path, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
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
