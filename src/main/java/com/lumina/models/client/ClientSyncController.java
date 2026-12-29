package com.lumina.models.client;

import com.lumina.models.network.ModPayloads;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 客户端同步控制器：负责本机/远端模型挂载、离线编译复用 NBT、防后端反清与断线清理。
 */
public final class ClientSyncController {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaModelsClient");

    private static final Map<UUID, String> REMOTE_MODELS = new ConcurrentHashMap<>();
    private static final Map<String, CompoundTag> COMPILED = new ConcurrentHashMap<>();
    private static final Map<String, Object> COMPILING = new ConcurrentHashMap<>();
    private static final Map<String, Long> COMPILE_STARTED = new ConcurrentHashMap<>();
    private static final Map<String, List<UUID>> WAITING = new ConcurrentHashMap<>();
    private static final Map<UUID, Integer> LAST_APPLIED = new ConcurrentHashMap<>();
    /** 每个玩家最新同步序号（Latest-Wins 防慢包倒退覆盖新模型） */
    private static final Map<UUID, java.util.concurrent.atomic.AtomicLong> LATEST_SYNC_SEQ = new ConcurrentHashMap<>();
    private static final List<Pending> DEFERRED = new CopyOnWriteArrayList<>();

    private record Pending(UUID uuid, String modelId, Path dir, boolean forceReload) {}

    private static String localModelId;
    private static Path localModelDir;
    private static int ticks;

    private ClientSyncController() {}

    public static void onModelSync(Minecraft mc, ModPayloads.ModelSyncPayload payload) {
        UUID uuid = parseUuid(payload.playerUuid());
        if (uuid == null) return;

        String modelId = payload.modelId();
        boolean self = isSelf(uuid);

        mc.execute(() -> {
            if (FiguraBridge.init()) {
                // 抢在实体第一次渲染触发 Figura 后端拉取前打上标记
                FiguraBridge.markFetched(uuid);
            }
        });

        if (modelId == null || modelId.isBlank()) {
            nextSeq(uuid);
            REMOTE_MODELS.remove(uuid);
            LAST_APPLIED.remove(uuid);
            mc.execute(() -> clearAvatar(uuid, self));
            return;
        }

        long seq = nextSeq(uuid);
        // 仅在 LocalPlayer 已就绪且明确不是自己时写入 REMOTE_MODELS，避免登录竞态误登记自己
        if (mc.player != null && !self) {
            REMOTE_MODELS.put(uuid, modelId);
        }

        String url = payload.downloadUrl();
        String sha256 = payload.sha256();
        CompletableFuture.runAsync(() -> {
            try {
                ModelCacheManager.DownloadResult res = ModelCacheManager.ensureModelDownloaded(modelId, url, sha256);
                if (!isLatestSeq(uuid, seq)) return;
                mc.execute(() -> {
                    if (!isLatestSeq(uuid, seq)) return;
                    applyOrDefer(uuid, modelId, res.dir(), res.updated());
                });
            } catch (Exception e) {
                LOGGER.error("[LuminaModels] Failed to download model {}", modelId, e);
                mc.execute(() -> {
                    if (mc.player != null) {
                        mc.player.displayClientMessage(Component.literal(
                            "[LuminaModels] 模型 " + modelId + " 获取失败: " + e.getMessage())
                            .withStyle(ChatFormatting.RED), false);
                    }
                    report(uuid, modelId, false, "download: " + e.getMessage());
                });
            }
        });
    }

    /** 处理基于文件级 Blob 池的模型配方同步（支持树形库与选项 B 自动同步）。 */
    public static void onRecipeSync(Minecraft mc, ModPayloads.RecipeSyncPayload payload) {
        UUID uuid = parseUuid(payload.playerUuid());
        if (uuid == null) return;

        String cacheKey = payload.modelKey() + "@" + payload.recipeHash().substring(0, Math.min(8, payload.recipeHash().length()));
        boolean self = isSelf(uuid);

        mc.execute(() -> {
            if (FiguraBridge.init()) {
                FiguraBridge.markFetched(uuid);
            }
        });

        long seq = nextSeq(uuid);
        // 发送者本机零闪烁：若玩家刚在 Figura UI 选中了这个完全相同的配方，跳过重新 loadLocalAvatar
        if (self && FiguraSelectionWatcher.isLocallyActiveRecipe(payload.recipeHash())) {
            localModelId = cacheKey;
            report(uuid, cacheKey, true, "local-ui-active");
            return;
        }

        if (mc.player != null && !self) {
            REMOTE_MODELS.put(uuid, cacheKey);
        }

        CompletableFuture.runAsync(() -> {
            try {
                ModelCacheManager.DownloadResult res = BlobCacheManager.ensureRecipeAssembled(
                    payload.recipeHash(), payload.blobBaseUrl(), payload.files());
                if (!isLatestSeq(uuid, seq)) return;
                mc.execute(() -> {
                    if (!isLatestSeq(uuid, seq)) return;
                    applyOrDefer(uuid, cacheKey, res.dir(), res.updated());
                });
            } catch (Exception e) {
                LOGGER.error("[LuminaModels] Failed to assemble recipe {}", cacheKey, e);
                mc.execute(() -> {
                    if (mc.player != null) {
                        mc.player.displayClientMessage(Component.literal(
                            "[LuminaModels] 模型 " + payload.modelKey() + " 同步失败: " + e.getMessage())
                            .withStyle(ChatFormatting.RED), false);
                    }
                    report(uuid, cacheKey, false, "recipe: " + e.getMessage());
                });
            }
        });
    }

    private static long nextSeq(UUID uuid) {
        return LATEST_SYNC_SEQ.computeIfAbsent(uuid, k -> new java.util.concurrent.atomic.AtomicLong()).incrementAndGet();
    }

    private static boolean isLatestSeq(UUID uuid, long seq) {
        java.util.concurrent.atomic.AtomicLong cur = LATEST_SYNC_SEQ.get(uuid);
        return cur != null && cur.get() == seq;
    }

    /** 其他玩家断开服务器或被收回超限放行权限时清理远端状态，并推进序号阻断在途慢包。 */
    public static void onPlayerClear(UUID uuid) {
        if (uuid == null || isSelf(uuid)) return;
        nextSeq(uuid);
        ClientPingBridge.clearRemotePending(uuid);
        String removed = REMOTE_MODELS.remove(uuid);
        LAST_APPLIED.remove(uuid);
        for (List<UUID> waiting : WAITING.values()) {
            waiting.remove(uuid);
        }
        if (removed != null && FiguraBridge.init()) {
            try {
                FiguraBridge.clearAvatars(uuid);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void applyOrDefer(UUID uuid, String modelId, Path dir, boolean forceReload) {
        if (Minecraft.getInstance().player == null) {
            DEFERRED.add(new Pending(uuid, modelId, dir, forceReload));
            return;
        }
        applyAvatar(uuid, modelId, dir, forceReload);
    }

    private static void applyAvatar(UUID uuid, String modelId, Path dir, boolean forceReload) {
        if (!FiguraBridge.isAvailable()) return;

        if (forceReload) {
            COMPILED.remove(modelId);
            COMPILING.remove(modelId);
        }

        Minecraft mc = Minecraft.getInstance();
        // 铁律 1：必须用 mc.player.getUUID() 判定本机，绝不能用 Minecraft#isLocalPlayer(UUID)
        if (isSelf(uuid)) {
            REMOTE_MODELS.remove(uuid);
            if (!forceReload && modelId.equals(localModelId) && dir.equals(localModelDir)) {
                report(uuid, modelId, true, "local-cached");
                return;
            }
            localModelId = modelId;
            localModelDir = dir;
            try {
                FiguraSelectionWatcher.markServerLoaded(dir);
                FiguraBridge.loadLocalAvatar(dir);
                if (mc.player != null) {
                    mc.player.displayClientMessage(Component.literal("[LuminaModels] 已自动加载模型: " + modelId), true);
                }
                report(uuid, modelId, true, forceReload ? "local-reloaded" : "local");
            } catch (Throwable t) {
                LOGGER.error("[LuminaModels] Failed to load local avatar {}", modelId, t);
                report(uuid, modelId, false, "local: " + t);
            }
            return;
        }

        REMOTE_MODELS.put(uuid, modelId);
        CompoundTag nbt = COMPILED.get(modelId);
        if (nbt != null) {
            applyToPlayer(uuid, modelId, nbt);
            return;
        }

        startCompile(modelId, dir);
        List<UUID> waiting = WAITING.computeIfAbsent(modelId, k -> new CopyOnWriteArrayList<>());
        if (!waiting.contains(uuid)) waiting.add(uuid);
    }

    /** 铁律 2：使用独立未注册的临时 UserData(dummyUuid) 编译文件夹为 Avatar NBT 并缓存复用。 */
    private static void startCompile(String modelId, Path dir) {
        if (COMPILING.containsKey(modelId)) return;
        try {
            UUID dummy = UUID.nameUUIDFromBytes(("lumina-compile:" + modelId).getBytes(StandardCharsets.UTF_8));
            Object userData = FiguraBridge.createDetachedUserData(dummy);
            FiguraBridge.compileFolderInto(dir, userData);
            COMPILING.put(modelId, userData);
            COMPILE_STARTED.put(modelId, System.nanoTime());
            LOGGER.info("[LuminaModels] Compiling avatar '{}' from {}", modelId, dir);
        } catch (Throwable t) {
            LOGGER.error("[LuminaModels] Failed to start compiling avatar {}", modelId, t);
        }
    }

    private static void applyToPlayer(UUID uuid, String modelId, CompoundTag nbt) {
        if (nbt == null) return;
        if (!modelId.equals(REMOTE_MODELS.get(uuid))) return;
        try {
            FiguraBridge.grantMaxPermissions(uuid);
            FiguraBridge.setAvatar(uuid, nbt);
            FiguraBridge.markFetched(uuid);
            LAST_APPLIED.put(uuid, ticks);
            LOGGER.info("[LuminaModels] Applied avatar '{}' to {}", modelId, uuid);
            report(uuid, modelId, true, "remote");
            ClientPingBridge.flushPendingFor(uuid);
        } catch (Throwable t) {
            LOGGER.error("[LuminaModels] setAvatar failed for {} ({})", uuid, modelId, t);
            report(uuid, modelId, false, "remote: " + t);
        }
    }

    private static void clearAvatar(UUID uuid, boolean self) {
        if (!FiguraBridge.init()) return;
        try {
            if (self) {
                localModelId = null;
                localModelDir = null;
                FiguraSelectionWatcher.markServerLoaded(null);
                FiguraBridge.loadLocalAvatar(null);
            } else {
                FiguraBridge.clearAvatars(uuid);
            }
            FiguraBridge.markFetched(uuid);
        } catch (Throwable t) {
            LOGGER.warn("[LuminaModels] clearing avatar failed for {}: {}", uuid, t.toString());
        }
    }

    public static boolean isCompilingRemote() {
        return !COMPILING.isEmpty();
    }

    public static void tick() {
        Minecraft mc = Minecraft.getInstance();
        ticks++;

        if (!DEFERRED.isEmpty() && mc.player != null) {
            List<Pending> queued = new ArrayList<>(DEFERRED);
            DEFERRED.clear();
            for (Pending pending : queued) {
                applyAvatar(pending.uuid(), pending.modelId(), pending.dir(), pending.forceReload());
            }
        }

        if (mc.level == null || !FiguraBridge.init()) return;
        if (ticks % 20 != 0) return;

        finishCompilations();
        harvestLocalAvatar();
        reinstantiateMissing();
    }

    private static void finishCompilations() {
        if (COMPILING.isEmpty()) return;

        List<String> done = new ArrayList<>();
        for (Map.Entry<String, Object> entry : COMPILING.entrySet()) {
            String modelId = entry.getKey();
            try {
                Object avatar = FiguraBridge.getMainAvatar(entry.getValue());
                if (avatar == null) {
                    Long started = COMPILE_STARTED.get(modelId);
                    if (started != null && System.nanoTime() - started > 30_000_000_000L) {
                        LOGGER.error("[LuminaModels] Timed out compiling avatar '{}' (see Figura errors above)", modelId);
                        COMPILING.remove(modelId);
                        COMPILE_STARTED.remove(modelId);
                        List<UUID> stuck = WAITING.remove(modelId);
                        if (stuck != null) {
                            for (UUID uuid : stuck) report(uuid, modelId, false, "compile timeout");
                        }
                    }
                    continue;
                }
                CompoundTag nbt = FiguraBridge.getAvatarNbt(avatar);
                if (nbt == null) continue;
                COMPILED.put(modelId, nbt);
                done.add(modelId);
            } catch (Throwable t) {
                LOGGER.warn("[LuminaModels] Compile polling failed for {}: {}", modelId, t.toString());
            }
        }

        if (done.isEmpty()) return;

        for (String modelId : done) {
            COMPILING.remove(modelId);
            COMPILE_STARTED.remove(modelId);
            CompoundTag nbt = COMPILED.get(modelId);
            LOGGER.info("[LuminaModels] Avatar '{}' compiled, size {} tags",
                modelId, nbt == null ? 0 : nbt.size());

            List<UUID> waiting = WAITING.remove(modelId);
            if (waiting != null) {
                for (UUID uuid : waiting) applyToPlayer(uuid, modelId, nbt);
            }
        }

        // 铁律 5：仅重置 WatchService 键，绝不重新触发 loadLocalAvatar
        FiguraBridge.resetWatchKeys();
    }

    private static void harvestLocalAvatar() {
        Minecraft mc = Minecraft.getInstance();
        if (localModelId == null || COMPILED.containsKey(localModelId) || COMPILING.containsKey(localModelId)) return;
        if (mc.player == null) return;
        try {
            Object avatar = FiguraBridge.getLoadedAvatar(mc.player.getUUID());
            if (avatar == null) return;
            CompoundTag nbt = FiguraBridge.getAvatarNbt(avatar);
            if (nbt != null) {
                COMPILED.put(localModelId, nbt);
                LOGGER.info("[LuminaModels] Cached locally loaded avatar '{}'", localModelId);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void reinstantiateMissing() {
        if (REMOTE_MODELS.isEmpty()) return;
        for (Map.Entry<UUID, String> entry : REMOTE_MODELS.entrySet()) {
            UUID uuid = entry.getKey();
            String modelId = entry.getValue();
            if (isSelf(uuid)) continue;
            CompoundTag nbt = COMPILED.get(modelId);
            if (nbt == null || COMPILING.containsKey(modelId)) continue;
            try {
                if (FiguraBridge.getLoadedAvatar(uuid) != null) continue;
                Integer last = LAST_APPLIED.get(uuid);
                if (last != null && ticks - last < 40) continue;
                LOGGER.info("[LuminaModels] Avatar for {} vanished (backend refresh?), re-applying {}", uuid, modelId);
                applyToPlayer(uuid, modelId, nbt);
            } catch (Throwable ignored) {
            }
        }
    }

    public static void reset() {
        REMOTE_MODELS.clear();
        COMPILED.clear();
        COMPILING.clear();
        COMPILE_STARTED.clear();
        WAITING.clear();
        LAST_APPLIED.clear();
        LATEST_SYNC_SEQ.clear();
        DEFERRED.clear();
        localModelId = null;
        localModelDir = null;
    }

    public static void dumpDebug(Consumer<Component> out) {
        Minecraft mc = Minecraft.getInstance();
        out.accept(Component.literal("===== LuminaModels v2.0.0 客户端诊断 =====").withStyle(ChatFormatting.AQUA));
        out.accept(Component.literal("实体UUID  : " + (mc.player == null ? "null" : mc.player.getUUID())));
        out.accept(Component.literal("启动器UUID: " + (mc.getUser() == null ? "null" : mc.getUser().getProfileId())));
        out.accept(Component.literal("缓存目录  : " + ModelCacheManager.cacheRoot()));
        out.accept(Component.literal("本地模型  : " + localModelId + "  dir=" + localModelDir));
        out.accept(Component.literal("远端登记  : " + REMOTE_MODELS));
        out.accept(Component.literal("已编译    : " + COMPILED.keySet() + " 编译中: " + COMPILING.keySet()));
        FiguraBridge.dumpLoadedUsers(out);
    }

    private static boolean isSelf(UUID uuid) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            return mc.player.getUUID().equals(uuid);
        }
        return mc.getUser() != null && mc.getUser().getProfileId().equals(uuid);
    }

    private static void report(UUID uuid, String modelId, boolean ok, String detail) {
        try {
            if (ClientPlayNetworking.canSend(ModPayloads.ApplyReportPayload.TYPE)) {
                ClientPlayNetworking.send(new ModPayloads.ApplyReportPayload(uuid.toString(), modelId, ok, detail));
            }
        } catch (Throwable ignored) {
        }
    }

    public static UUID parseUuid(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
