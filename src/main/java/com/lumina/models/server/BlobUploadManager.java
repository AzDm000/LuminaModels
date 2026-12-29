package com.lumina.models.server;

import com.lumina.models.config.ModelConfig;
import com.lumina.models.network.ModPayloads;
import com.lumina.models.permission.LuckPermsBridge;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;

/**
 * 基于文件级 Blob 池的统一上传与自动同步管理器。
 * 同时承接：
 * 1. 选项 B：客户端 Figura UI 触发的全自动同步（不污染公共列表，严格执行 0/1/2 级上限）；
 * 2. 树形公共模型库上架（/model upload [family/variant] [显示名]，可信资源不参与 1/2 级屏蔽但计入 0 级总上限）。
 */
public final class BlobUploadManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaModels");
    public static final int CHUNK_SIZE = 24 * 1024;
    private static final int MAX_CHUNKS_PER_BLOB = 4096;
    private static final long SESSION_TIMEOUT_MS = 5 * 60 * 1000L;

    private static final Map<UUID, BlobSession> SESSIONS = new ConcurrentHashMap<>();

    private BlobUploadManager() {}

    private static final class BlobPartState {
        final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int received = 0;
        int total = -1;
    }

    private static final class BlobSession {
        final String sessionId;
        final UUID ownerUuid;
        final String modelId;
        final String displayName;
        final String recipeHash;
        final long compressedSize;
        final boolean catalogUpload;
        final Map<String, String> files;
        final Set<String> pendingBlobs;
        final List<String> uploadedBlobs = new ArrayList<>();
        final Map<String, BlobPartState> parts = new LinkedHashMap<>();
        final long startedAt = System.currentTimeMillis();

        BlobSession(String sessionId, UUID ownerUuid, String modelId, String displayName,
                    String recipeHash, long compressedSize, boolean catalogUpload,
                    Map<String, String> files, List<String> missing) {
            this.sessionId = sessionId;
            this.ownerUuid = ownerUuid;
            this.modelId = modelId;
            this.displayName = displayName;
            this.recipeHash = recipeHash;
            this.compressedSize = compressedSize;
            this.catalogUpload = catalogUpload;
            this.files = new LinkedHashMap<>(files);
            this.pendingBlobs = new LinkedHashSet<>(missing);
        }
    }

    public static void onDisconnect(UUID uuid) {
        SESSIONS.remove(uuid);
    }

    /** 服务端发起树形 /model upload 扫描请求。 */
    public static void beginCatalogUpload(ServerPlayer player, String targetRef, String displayName) {
        if (!ServerPlayNetworking.canSend(player, ModPayloads.CatalogScanRequestPayload.TYPE)) {
            msg(player, "你尚未升级到 LuminaModels v2.1+ 客户端组件，无法使用树形增量上传。", ChatFormatting.RED);
            return;
        }
        String ref = targetRef == null ? "" : targetRef.trim();
        String name = displayName == null ? "" : displayName.trim();
        ServerPlayNetworking.send(player, new ModPayloads.CatalogScanRequestPayload(ref, name));
        msg(player, "正在扫描本地模型文件并与服务端去重比对…", ChatFormatting.GRAY);
    }

    /** 收到客户端上报的模型文件哈希表（来自 Figura UI 自动同步 或 /model upload 扫描）。 */
    public static void onClientAvatarChanged(ServerPlayer player, ModPayloads.ClientAvatarChangedPayload payload) {
        MinecraftServer server = player.getServer();
        if (server == null) return;
        UUID uuid = player.getUUID();

        if (payload.cleared()) {
            SESSIONS.remove(uuid);
            AutoSyncRegistry.remove(uuid);
            PingStateManager.clearState(uuid);
            if (ModelConfig.SELECTIONS.remove(uuid) != null) {
                ModelConfig.saveSelections();
            }
            SyncManager.broadcastClearModel(server, uuid);
            return;
        }

        boolean isCatalog = payload.catalogUpload();
        if (isCatalog) {
            if (!LuckPermsBridge.hasAdminAccess(player)) {
                msg(player, "上架公共模型库需要管理权限。", ChatFormatting.RED);
                return;
            }
        } else {
            if (!LuckPermsBridge.hasUseAccess(player)) return;
        }

        Map<String, String> files = payload.files();
        if (files == null || files.isEmpty() || !files.containsKey("avatar.json")) {
            if (isCatalog) msg(player, "模型目录缺少根目录 avatar.json，已中止。", ChatFormatting.RED);
            return;
        }

        // 校验所有路径安全与哈希合法
        for (Map.Entry<String, String> e : files.entrySet()) {
            String rel = e.getKey().replace('\\', '/');
            if (rel.startsWith("/") || rel.contains("../") || rel.equals("..") || rel.contains(":")
                || !BlobStore.isValidHash(e.getValue())) {
                if (isCatalog) msg(player, "包含非法文件路径或哈希: " + rel, ChatFormatting.RED);
                return;
            }
        }

        ModelConfig cfg = ModelConfig.get();
        long cSize = Math.max(0L, payload.compressedSize());

        // 选项 B 的 1 级上限：超出后不予保存于服务器，静默拒绝向其他玩家同步
        if (!isCatalog && cSize > cfg.tier1MaxBytes) {
            SESSIONS.remove(uuid);
            AutoSyncRegistry.remove(uuid);
            LOGGER.info("[LuminaModels] Auto-sync silently rejected for {} ({}): {} bytes > tier1 ({} bytes)",
                player.getGameProfile().getName(), payload.modelId(), cSize, cfg.tier1MaxBytes);
            // 若该玩家之前有同步过其他模型，现在切到了超 1 级上限的模型，对他人恢复原版
            SyncManager.syncPlayerToAll(server, player);
            return;
        }

        // 计算服务端缺失的 Blob 列表（内容寻址去重！）
        List<String> missing = new ArrayList<>();
        Set<String> uniqueHashes = new LinkedHashSet<>(files.values());
        for (String h : uniqueHashes) {
            if (!BlobStore.hasBlob(h)) {
                missing.add(h.toLowerCase(Locale.ROOT));
            }
        }

        // 0 级上限（全局资源总量熔断，可信库与自动同步均计入）
        if (!missing.isEmpty() && BlobStore.totalStoredBytes() + cSize > cfg.tier0GlobalMaxBytes) {
            SESSIONS.remove(uuid);
            LOGGER.warn("[LuminaModels] Tier-0 global storage cap reached ({} + {} > {}), rejecting '{}'",
                BlobStore.totalStoredBytes(), cSize, cfg.tier0GlobalMaxBytes, payload.modelId());
            if (isCatalog) {
                msg(player, "服务端模型总存储已达 0 级上限 (" + formatMb(cfg.tier0GlobalMaxBytes) + ")，无法上线新资源。", ChatFormatting.RED);
            }
            return;
        }

        // 中途切换自动抢占旧上传会话
        SESSIONS.remove(uuid);

        if (missing.isEmpty()) {
            // 全部 Blob 服务端均已存在：零上传，直接秒同步 / 秒上架！
            LOGGER.info("[LuminaModels] Zero-upload dedup hit for {} ('{}', {} files)",
                player.getGameProfile().getName(), payload.modelId(), files.size());
            if (isCatalog) {
                finalizeCatalogUpload(server, player, payload.modelId(), payload.displayName(),
                    payload.recipeHash(), cSize, files, true);
            } else {
                finalizeAutoSync(server, player, payload.modelId(), payload.displayName(),
                    payload.recipeHash(), cSize, files);
            }
            return;
        }

        // 需要增量上传缺失的 Blob
        if (!ServerPlayNetworking.canSend(player, ModPayloads.BlobUploadPlanPayload.TYPE)) return;
        String sid = UUID.randomUUID().toString().substring(0, 12);
        BlobSession session = new BlobSession(
            sid, uuid, payload.modelId(), payload.displayName(),
            payload.recipeHash(), cSize, isCatalog, files, missing);
        SESSIONS.put(uuid, session);

        ServerPlayNetworking.send(player, new ModPayloads.BlobUploadPlanPayload(sid, payload.modelId(), missing, CHUNK_SIZE));
        if (isCatalog) {
            msg(player, "去重完成：共 " + uniqueHashes.size() + " 个文件，仅需增量上传 "
                + missing.size() + " 个差异文件…", ChatFormatting.GREEN);
        } else {
            player.displayClientMessage(Component.literal(
                "[LuminaModels] 正在自动增量同步 " + missing.size() + " 个新文件…").withStyle(ChatFormatting.GRAY), true);
        }
    }

    public static void onBlobChunk(ServerPlayer player, ModPayloads.BlobChunkPayload payload) {
        UUID uuid = player.getUUID();
        BlobSession session = SESSIONS.get(uuid);
        if (session == null || !session.sessionId.equals(payload.sessionId())) return;

        if (System.currentTimeMillis() - session.startedAt > SESSION_TIMEOUT_MS) {
            SESSIONS.remove(uuid);
            if (session.catalogUpload) msg(player, "增量上传超时已中止。", ChatFormatting.RED);
            return;
        }

        String hash = payload.blobHash().toLowerCase(Locale.ROOT);
        if (!session.pendingBlobs.contains(hash)) return;

        BlobPartState st = session.parts.computeIfAbsent(hash, k -> new BlobPartState());
        if (st.total < 0) {
            if (payload.total() <= 0 || payload.total() > MAX_CHUNKS_PER_BLOB) {
                SESSIONS.remove(uuid);
                return;
            }
            st.total = payload.total();
        }
        if (payload.index() != st.received || payload.total() != st.total) {
            SESSIONS.remove(uuid);
            if (session.catalogUpload) msg(player, "上传分片顺序异常，已中止。", ChatFormatting.RED);
            return;
        }
        byte[] data = payload.data();
        if (data != null && data.length > 0) {
            st.buf.write(data, 0, data.length);
        }
        st.received++;

        if (st.received >= st.total) {
            byte[] gzipped = st.buf.toByteArray();
            session.parts.remove(hash);
            try {
                // 校验解压后原始内容与宣称的 sha256 一致
                byte[] raw = gunzip(gzipped);
                String actual = ModelConfig.sha256Hex(raw).toLowerCase(Locale.ROOT);
                if (!hash.equals(actual)) {
                    SESSIONS.remove(uuid);
                    if (session.catalogUpload) msg(player, "文件哈希校验失败，已中止上传。", ChatFormatting.RED);
                    return;
                }
                BlobStore.putBlob(hash, gzipped);
                session.pendingBlobs.remove(hash);
                session.uploadedBlobs.add(hash);
            } catch (Exception e) {
                SESSIONS.remove(uuid);
                LOGGER.error("[LuminaModels] Blob verify/save failed for {}", hash, e);
                if (session.catalogUpload) msg(player, "保存文件失败: " + e.getMessage(), ChatFormatting.RED);
                return;
            }

            if (session.pendingBlobs.isEmpty()) {
                SESSIONS.remove(uuid);
                publishAndFinalize(player, session);
            }
        }
    }

    private static void publishAndFinalize(ServerPlayer player, BlobSession session) {
        MinecraftServer server = player.getServer();
        if (server == null) return;
        List<String> toPublish = new ArrayList<>(session.uploadedBlobs);

        CompletableFuture.runAsync(() -> {
            try {
                // 严格先发布到 CDN，再向全服广播（避免其他玩家抢跑 404）
                BlobStore.publishBlobsToCdn(toPublish);
                server.execute(() -> {
                    ServerPlayer online = server.getPlayerList().getPlayer(session.ownerUuid);
                    if (online == null) return;
                    if (session.catalogUpload) {
                        finalizeCatalogUpload(server, online, session.modelId, session.displayName,
                            session.recipeHash, session.compressedSize, session.files, false);
                    } else {
                        finalizeAutoSync(server, online, session.modelId, session.displayName,
                            session.recipeHash, session.compressedSize, session.files);
                    }
                });
            } catch (Exception e) {
                LOGGER.error("[LuminaModels] CDN blob publish failed for {}", session.modelId, e);
                server.execute(() -> {
                    ServerPlayer online = server.getPlayerList().getPlayer(session.ownerUuid);
                    if (online != null && session.catalogUpload) {
                        msg(online, "CDN 发布失败: " + e.getMessage(), ChatFormatting.RED);
                    }
                });
            }
        });
    }

    private static void finalizeCatalogUpload(MinecraftServer server, ServerPlayer player,
                                              String rawRef, String requestedName,
                                              String recipeHash, long compressedSize,
                                              Map<String, String> files, boolean zeroUpload) {
        ModelConfig cfg = ModelConfig.get();
        String familyId;
        String variantId;

        int slash = rawRef.indexOf('/');
        if (slash > 0 && slash < rawRef.length() - 1) {
            familyId = sanitizeId(rawRef.substring(0, slash));
            variantId = sanitizeId(rawRef.substring(slash + 1));
        } else {
            variantId = sanitizeId(rawRef);
            // 自动同源识别：按贴图/音频/几何 Blob 哈希重合度归入已有 Family
            ModelConfig.FamilyEntry homo = cfg.findHomologousFamily(files);
            if (homo != null) {
                familyId = homo.id;
            } else {
                familyId = sanitizeId(ModelConfig.inferFamilyPrefix(variantId));
            }
        }

        String display = (requestedName != null && !requestedName.isBlank()) ? requestedName : variantId;
        boolean added = cfg.upsertTreeVariant(familyId, familyId, variantId, display, recipeHash, compressedSize, files);
        ModelConfig.saveConfig();

        String fullKey = familyId + "/" + variantId;
        ModelConfig.SELECTIONS.put(player.getUUID(), fullKey);
        ModelConfig.saveSelections();
        AutoSyncRegistry.remove(player.getUUID());
        PingStateManager.clearState(player.getUUID());

        msg(player, (added ? "新版本已上架至树形库：" : "树形库版本已更新：")
            + fullKey + " (" + display + ")" + (zeroUpload ? " [秒级去重完成]" : ""), ChatFormatting.GREEN);

        // 广播给全服在线玩家（可信资源不受 2 级屏蔽）
        SyncManager.syncPlayerToAll(server, player);
        for (ServerPlayer online : server.getPlayerList().getPlayers()) {
            online.sendSystemMessage(Component.literal(
                "[LuminaModels] " + (added ? "树形模型库新增: " : "树形模型库更新: ")
                    + familyId + " / " + display + "，输入 /model 即可查看切换")
                .withStyle(ChatFormatting.AQUA));
        }
    }

    private static void finalizeAutoSync(MinecraftServer server, ServerPlayer player,
                                         String modelId, String displayName,
                                         String recipeHash, long compressedSize,
                                         Map<String, String> files) {
        UUID uuid = player.getUUID();
        // 选项 B：绝不写入 config.json 公共列表，仅记录在临时在线自动同步表
        if (ModelConfig.SELECTIONS.remove(uuid) != null) {
            ModelConfig.saveSelections();
        }
        String key = "auto:" + sanitizeId(modelId);
        String name = (displayName != null && !displayName.isBlank()) ? displayName : modelId;
        AutoSyncRegistry.ActiveAutoModel prev = AutoSyncRegistry.get(uuid);
        boolean modelChanged = (prev == null || !recipeHash.equalsIgnoreCase(prev.recipeHash()));
        if (modelChanged) {
            PingStateManager.clearState(uuid);
        }
        AutoSyncRegistry.put(uuid, key, name, recipeHash, compressedSize, files);

        boolean overTier2 = compressedSize > ModelConfig.get().tier2AutoSyncMaxBytes;
        if (overTier2) {
            player.displayClientMessage(Component.literal(
                "[LuminaModels] 模型「" + name + "」(" + formatMb(compressedSize)
                    + ") 超过自动加载阈值，已保存至云端；其他玩家可在 /model consent 中放行")
                .withStyle(ChatFormatting.YELLOW), false);
        } else {
            player.displayClientMessage(Component.literal(
                "[LuminaModels] 已自动同步模型「" + name + "」给全服玩家").withStyle(ChatFormatting.GREEN), true);
        }

        SyncManager.syncPlayerToAll(server, player);
    }

    private static byte[] gunzip(byte[] gzipped) throws Exception {
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(gzipped));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            long total = 0;
            long max = ModelConfig.get().uploadMaxUncompressedBytes;
            while ((n = gis.read(buf)) > 0) {
                total += n;
                if (total > max) throw new IllegalStateException("单个文件解压超过安全上限");
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static String sanitizeId(String raw) {
        if (raw == null) return "model";
        StringBuilder sb = new StringBuilder();
        for (char c : raw.toCharArray()) {
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || c == '_' || c == '-' || c == '.') {
                sb.append(c);
            }
        }
        String s = sb.toString();
        if (s.isEmpty()) s = "m_" + Integer.toHexString(raw.hashCode());
        return s.length() > 48 ? s.substring(0, 48) : s;
    }

    public static String formatMb(long bytes) {
        return String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0));
    }

    private static void msg(ServerPlayer player, String text, ChatFormatting color) {
        player.sendSystemMessage(Component.literal("[LuminaModels] " + text).withStyle(color));
    }
}
