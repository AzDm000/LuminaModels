package com.lumina.models.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lumina.models.config.ModelConfig;
import com.lumina.models.network.ModPayloads;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.zip.GZIPOutputStream;

/**
 * 客户端文件级增量 Blob 上传器（同时服务于选项 B 自动同步 与 /model upload 树形上架）。
 */
public final class ClientBlobUploader {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaModelsClient");

    public record ScannedAvatar(
        Path dir,
        String displayName,
        String recipeHash,
        long compressedSize,
        Map<String, String> files,
        Map<String, Path> hashToLocalPath
    ) {}

    /** modelId -> 最近一次扫描的本地目录与哈希映射，供服务端返回缺失 Blob 列表后按需读取 */
    private static final Map<String, ScannedAvatar> SCANNED = new ConcurrentHashMap<>();
    private static final Deque<ModPayloads.BlobChunkPayload> OUTGOING = new ConcurrentLinkedDeque<>();

    private static int totalChunks;
    private static int sentChunks;

    private ClientBlobUploader() {}

    public static ScannedAvatar scanDirectory(Path dir) throws Exception {
        if (dir == null || !Files.isDirectory(dir) || !Files.exists(dir.resolve("avatar.json"))) {
            throw new IllegalArgumentException("无效的 Figura 模型目录（缺少 avatar.json）");
        }
        List<Path> regularFiles = new ArrayList<>();
        try (var walk = Files.walk(dir)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                if (Files.isDirectory(p)) continue;
                String rel = dir.relativize(p).toString().replace('\\', '/');
                if (rel.isEmpty() || rel.startsWith(".lumina-") || rel.contains("/.lumina-")) continue;
                regularFiles.add(p);
            }
        }
        regularFiles.sort((a, b) -> dir.relativize(a).toString().replace('\\', '/')
            .compareTo(dir.relativize(b).toString().replace('\\', '/')));

        Map<String, String> files = new LinkedHashMap<>();
        Map<String, Path> hashToPath = new LinkedHashMap<>();
        StringBuilder recipeBuilder = new StringBuilder();
        long compressedTotal = 0L;

        for (Path p : regularFiles) {
            String rel = dir.relativize(p).toString().replace('\\', '/');
            byte[] raw = Files.readAllBytes(p);
            String sha = ModelConfig.sha256Hex(raw).toLowerCase(Locale.ROOT);
            files.put(rel, sha);
            hashToPath.putIfAbsent(sha, p);
            recipeBuilder.append(rel).append('=').append(sha).append('\n');
            compressedTotal += gzipBytes(raw).length;
        }

        String recipeHash = ModelConfig.sha256Hex(recipeBuilder.toString().getBytes(StandardCharsets.UTF_8))
            .toLowerCase(Locale.ROOT);
        String displayName = readDisplayName(dir);
        return new ScannedAvatar(dir, displayName, recipeHash, compressedTotal, files, hashToPath);
    }

    public static void rememberScanned(String modelId, ScannedAvatar scanned) {
        if (modelId != null && scanned != null) {
            SCANNED.put(modelId, scanned);
        }
    }

    /** 响应服务端 /model upload 的树形扫描请求。 */
    public static void onCatalogScanRequest(ModPayloads.CatalogScanRequestPayload payload) {
        Minecraft mc = Minecraft.getInstance();
        String targetRef = payload.targetRef() == null ? "" : payload.targetRef().trim();
        String reqName = payload.displayName() == null ? "" : payload.displayName().trim();

        Path dir = resolveCatalogUploadDir(targetRef);
        if (dir == null) {
            if (mc.player != null) {
                mc.player.displayClientMessage(Component.literal(
                    "[LuminaModels] 未找到可上传的本地模型目录：请先在 Figura 选中模型，或指定 figura/avatars/ 下存在的目录名")
                    .withStyle(ChatFormatting.RED), false);
            }
            return;
        }
        // 若上传的是当前 Figura 选中的目录，先确认其在 Figura 中已成功加载且无脚本报错
        Path currentLoaded = FiguraBridge.getLastLoadedPath();
        if (mc.player != null && currentLoaded != null
            && dir.toAbsolutePath().normalize().equals(currentLoaded.toAbsolutePath().normalize())
            && !FiguraBridge.isAvatarHealthy(mc.player.getUUID())) {
            mc.player.displayClientMessage(Component.literal(
                "[LuminaModels] 当前模型在 Figura 中加载失败或存在脚本错误，已阻止上传！").withStyle(ChatFormatting.RED), false);
            return;
        }

        final String finalRef = targetRef.isEmpty() ? dir.getFileName().toString() : targetRef;
        CompletableFuture.runAsync(() -> {
            try {
                ScannedAvatar scanned = scanDirectory(dir);
                String finalDisplay = !reqName.isEmpty() ? reqName : scanned.displayName();
                rememberScanned(finalRef, scanned);
                mc.execute(() -> {
                    if (ClientPlayNetworking.canSend(ModPayloads.ClientAvatarChangedPayload.TYPE)) {
                        ClientPlayNetworking.send(new ModPayloads.ClientAvatarChangedPayload(
                            finalRef, finalDisplay, scanned.recipeHash(), scanned.compressedSize(),
                            false, true, scanned.files()));
                    }
                });
            } catch (Exception e) {
                LOGGER.error("[LuminaModels] Catalog scan failed", e);
                mc.execute(() -> {
                    if (mc.player != null) {
                        mc.player.displayClientMessage(Component.literal(
                            "[LuminaModels] 扫描模型失败: " + e.getMessage()).withStyle(ChatFormatting.RED), false);
                    }
                });
            }
        });
    }

    /** 响应服务端下发的缺失 Blob 计划，仅压缩并分片发送服务端缺失的文件。 */
    public static void onBlobUploadPlan(ModPayloads.BlobUploadPlanPayload payload) {
        Minecraft mc = Minecraft.getInstance();
        ScannedAvatar scanned = SCANNED.get(payload.modelId());
        if (scanned == null) {
            LOGGER.warn("[LuminaModels] No scanned avatar found for blob upload plan '{}'", payload.modelId());
            return;
        }
        int chunkSize = Math.max(4 * 1024, payload.chunkSize());
        List<String> missing = payload.missingHashes();

        CompletableFuture.runAsync(() -> {
            try {
                List<ModPayloads.BlobChunkPayload> batch = new ArrayList<>();
                for (String hash : missing) {
                    Path local = scanned.hashToLocalPath().get(hash.toLowerCase(Locale.ROOT));
                    if (local == null || !Files.isRegularFile(local)) {
                        throw new IllegalStateException("本地缺少待上传文件: " + hash);
                    }
                    byte[] gz = gzipBytes(Files.readAllBytes(local));
                    int total = Math.max(1, (gz.length + chunkSize - 1) / chunkSize);
                    for (int i = 0; i < total; i++) {
                        int from = i * chunkSize;
                        int to = Math.min(gz.length, from + chunkSize);
                        batch.add(new ModPayloads.BlobChunkPayload(
                            payload.sessionId(), hash, i, total, Arrays.copyOfRange(gz, from, to)));
                    }
                }
                mc.execute(() -> {
                    OUTGOING.clear();
                    OUTGOING.addAll(batch);
                    totalChunks = batch.size();
                    sentChunks = 0;
                });
            } catch (Exception e) {
                LOGGER.error("[LuminaModels] Preparing blob chunks failed", e);
            }
        });
    }

    public static void tick() {
        if (OUTGOING.isEmpty()) return;
        for (int i = 0; i < 2 && !OUTGOING.isEmpty(); i++) {
            ModPayloads.BlobChunkPayload chunk = OUTGOING.poll();
            try {
                ClientPlayNetworking.send(chunk);
                sentChunks++;
            } catch (Throwable t) {
                LOGGER.error("[LuminaModels] Failed to send blob chunk", t);
                OUTGOING.clear();
                return;
            }
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null && totalChunks > 0 && (sentChunks % 10 == 0 || sentChunks >= totalChunks)) {
            int pct = Math.min(100, sentChunks * 100 / totalChunks);
            mc.player.displayClientMessage(Component.literal("[LuminaModels] 增量同步中 " + pct + "%"), true);
        }
    }

    public static void reset() {
        OUTGOING.clear();
        SCANNED.clear();
        totalChunks = 0;
        sentChunks = 0;
    }

    private static Path resolveCatalogUploadDir(String targetRef) {
        Path avatarsRoot = FabricLoader.getInstance().getGameDir().resolve("figura").resolve("avatars");
        if (!targetRef.isEmpty()) {
            // 先尝试精确目录名或 variant 段目录名
            String folder = targetRef.contains("/") ? targetRef.substring(targetRef.indexOf('/') + 1) : targetRef;
            Path direct = avatarsRoot.resolve(folder);
            if (Files.isDirectory(direct) && Files.exists(direct.resolve("avatar.json"))) {
                return direct;
            }
        }
        // 回退到当前 Figura UI 正在加载的本地目录（排除缓存目录）
        Path current = FiguraBridge.getLastLoadedPath();
        if (current != null && Files.isDirectory(current) && Files.exists(current.resolve("avatar.json"))
            && !current.toAbsolutePath().normalize().startsWith(ModelCacheManager.cacheRoot().toAbsolutePath().normalize())) {
            return current;
        }
        return null;
    }

    private static String readDisplayName(Path dir) {
        try {
            Path json = dir.resolve("avatar.json");
            if (Files.isRegularFile(json)) {
                JsonObject obj = JsonParser.parseString(Files.readString(json, StandardCharsets.UTF_8)).getAsJsonObject();
                if (obj.has("name") && !obj.get("name").isJsonNull()) {
                    String n = obj.get("name").getAsString().trim();
                    if (!n.isEmpty()) return n;
                }
            }
        } catch (Exception ignored) {
        }
        return dir.getFileName().toString();
    }

    private static byte[] gzipBytes(byte[] raw) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gos = new GZIPOutputStream(out)) {
            gos.write(raw);
        }
        return out.toByteArray();
    }
}
