package com.lumina.models.client;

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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Deque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 客户端模型打包与限速分片上传器。
 * 严格从玩家本地开发目录 figura/avatars/<modelId> 打包，跳过缓存元数据文件。
 */
public final class ClientUploadManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaModelsClient");
    private static final Deque<ModPayloads.UploadChunkPayload> OUTGOING_CHUNKS = new ConcurrentLinkedDeque<>();

    private static String uploadModelId;
    private static int uploadChunksTotal;
    private static int uploadChunksSent;

    private ClientUploadManager() {}

    public static void startUpload(ModPayloads.UploadReadyPayload payload) {
        Minecraft mc = Minecraft.getInstance();
        Path dir = avatarDirForModel(payload.modelId());
        if (dir == null) {
            abort(payload.modelId(), "本地 figura/avatars/ 下未找到同名有效目录 "
                + payload.modelId() + "（已中止，防止误覆盖）");
            return;
        }
        int chunkSize = Math.max(4 * 1024, payload.chunkSize());
        CompletableFuture.runAsync(() -> {
            try {
                byte[] zip = zipDirectory(dir);
                if (zip.length == 0) {
                    mc.execute(() -> abort(payload.modelId(), "模型目录是空的"));
                    return;
                }
                if (zip.length > payload.maxBytes()) {
                    mc.execute(() -> abort(payload.modelId(),
                        "模型太大: " + zip.length + " 字节 (上限 " + payload.maxBytes() + ")"));
                    return;
                }
                int total = (zip.length + chunkSize - 1) / chunkSize;
                mc.execute(() -> {
                    OUTGOING_CHUNKS.clear();
                    uploadModelId = payload.modelId();
                    uploadChunksTotal = total;
                    uploadChunksSent = 0;
                    for (int i = 0; i < total; i++) {
                        int from = i * chunkSize;
                        int to = Math.min(zip.length, from + chunkSize);
                        OUTGOING_CHUNKS.add(new ModPayloads.UploadChunkPayload(
                            payload.modelId(), i, total, Arrays.copyOfRange(zip, from, to)));
                    }
                    if (mc.player != null) {
                        mc.player.displayClientMessage(Component.literal(
                            "[LuminaModels] 已打包 " + zip.length + " 字节，开始上传 " + total + " 片"), true);
                    }
                });
            } catch (Exception e) {
                LOGGER.error("[LuminaModels] failed to zip model for upload", e);
                mc.execute(() -> abort(payload.modelId(), "打包失败: " + e.getMessage()));
            }
        });
    }

    public static void onUploadResult(ModPayloads.UploadResultPayload payload) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.displayClientMessage(Component.literal("[LuminaModels] " + payload.message())
                .withStyle(payload.ok() ? ChatFormatting.GREEN : ChatFormatting.RED), false);
        }
    }

    /** 每 tick 限速发送 2 片，避免灌满连接。 */
    public static void tick() {
        if (OUTGOING_CHUNKS.isEmpty()) return;
        for (int i = 0; i < 2 && !OUTGOING_CHUNKS.isEmpty(); i++) {
            ModPayloads.UploadChunkPayload chunk = OUTGOING_CHUNKS.poll();
            try {
                ClientPlayNetworking.send(chunk);
                uploadChunksSent++;
            } catch (Throwable t) {
                LOGGER.error("[LuminaModels] sending upload chunk failed", t);
                OUTGOING_CHUNKS.clear();
                abort(uploadModelId, "发送分片失败: " + t.getMessage());
                return;
            }
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null && uploadChunksTotal > 0
            && (uploadChunksSent % 10 == 0 || uploadChunksSent >= uploadChunksTotal)) {
            int pct = Math.min(100, uploadChunksSent * 100 / uploadChunksTotal);
            mc.player.displayClientMessage(Component.literal("[LuminaModels] 上传中 " + pct + "%"), true);
        }
    }

    public static void reset() {
        OUTGOING_CHUNKS.clear();
        uploadModelId = null;
        uploadChunksTotal = 0;
        uploadChunksSent = 0;
    }

    private static void abort(String modelId, String reason) {
        reset();
        try {
            ClientPlayNetworking.send(new ModPayloads.UploadAbortPayload(modelId == null ? "" : modelId, reason));
        } catch (Throwable ignored) {
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.displayClientMessage(Component.literal("[LuminaModels] " + reason).withStyle(ChatFormatting.RED), false);
        }
    }

    private static Path avatarDirForModel(String modelId) {
        if (!ModelConfig.isValidModelId(modelId)) return null;
        Path dir = FabricLoader.getInstance().getGameDir()
            .resolve("figura").resolve("avatars").resolve(modelId);
        return Files.isDirectory(dir) && Files.exists(dir.resolve("avatar.json")) ? dir : null;
    }

    private static byte[] zipDirectory(Path dir) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(buffer);
             var walk = Files.walk(dir)) {
            for (Path path : (Iterable<Path>) walk::iterator) {
                if (Files.isDirectory(path)) continue;
                String rel = dir.relativize(path).toString().replace('\\', '/');
                if (rel.isEmpty() || rel.equals(".lumina-meta") || rel.equals(".lumina-sha256")) continue;
                zos.putNextEntry(new ZipEntry(rel));
                Files.copy(path, zos);
                zos.closeEntry();
            }
        }
        return buffer.toByteArray();
    }
}
