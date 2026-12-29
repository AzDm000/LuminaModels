package com.lumina.models.client;

import com.lumina.models.network.ModPayloads;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;

/**
 * Figura UI 选模/清空自动监听与防抖上报器（选项 B 全自动同步）。
 * - 忽略服务端下发的托管缓存目录（config/lumina_models/cache/），绝不反推死循环；
 * - 30 tick (1.5s) 防抖，避免快速浏览模型列表时触发冗余上传与广播；
 * - 记录当前本机活跃 recipeHash，供服务端回传广播时实现本机零闪烁跳过重载。
 */
public final class FiguraSelectionWatcher {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaModelsClient");
    private static final int DEBOUNCE_TICKS = 30;

    private static Path observedPath;
    private static Object observedAvatarRef;
    private static boolean pendingChange;
    private static int debounceCountdown;

    private static volatile String lastReportedRecipeHash = "";
    private static volatile Path lastReportedPath;
    private static boolean hadActiveAvatar;

    private FiguraSelectionWatcher() {}

    public static boolean isLocallyActiveRecipe(String recipeHash) {
        return recipeHash != null && !recipeHash.isEmpty() && recipeHash.equalsIgnoreCase(lastReportedRecipeHash);
    }

    /** /model refresh 兜底触发：强制重扫当前 Figura 本地模型并上报服务端。 */
    public static void forceRescan() {
        lastReportedRecipeHash = "";
        lastReportedPath = null;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return;
        Path currentPath = FiguraBridge.getLastLoadedPath();
        Path normCurrent = currentPath != null ? currentPath.toAbsolutePath().normalize() : null;
        Path cacheRoot = ModelCacheManager.cacheRoot().toAbsolutePath().normalize();
        if (normCurrent != null && !normCurrent.startsWith(cacheRoot)) {
            Object avatar = null;
            try {
                avatar = FiguraBridge.getLoadedAvatar(mc.player.getUUID());
            } catch (Throwable ignored) {}
            if (avatar != null) {
                dispatchObservedChange(mc, normCurrent, avatar);
            }
        }
    }

    /** 服务端主动下发本机模型时调用，避免 watcher 把服务端加载误判为玩家手动切换。 */
    public static void markServerLoaded(Path dir) {
        observedPath = dir != null ? dir.toAbsolutePath().normalize() : null;
        pendingChange = false;
        hadActiveAvatar = (dir != null);
        lastReportedRecipeHash = "";
        ClientPingBridge.clearLocalState();
    }

    public static void tick() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return;
        if (!ClientPlayNetworking.canSend(ModPayloads.ClientAvatarChangedPayload.TYPE)) return;
        if (!FiguraBridge.isAvailable()) return;

        if (ClientSyncController.isCompilingRemote()) {
            return;
        }

        Path currentPath = FiguraBridge.getLastLoadedPath();
        Path normCurrent = currentPath != null ? currentPath.toAbsolutePath().normalize() : null;
        Object currentAvatar = null;
        try {
            currentAvatar = FiguraBridge.getLoadedAvatar(mc.player.getUUID());
        } catch (Throwable ignored) {
        }

        Path cacheRoot = ModelCacheManager.cacheRoot().toAbsolutePath().normalize();
        boolean isServerCache = normCurrent != null && normCurrent.startsWith(cacheRoot);

        // 关键修复：远端编译或 resetWatchKeys() 会把 LocalAvatarLoader.lastLoadedPath 清成 null，
        // 但本机实体上的 currentAvatar 仍然存在！此时绝不能误判为玩家手动清空！
        if (normCurrent == null && currentAvatar != null) {
            observedAvatarRef = currentAvatar;
            hadActiveAvatar = true;
            pendingChange = false;
            return;
        }

        if (!isServerCache) {
            boolean pathChanged = (normCurrent == null ? observedPath != null : !normCurrent.equals(observedPath));
            boolean clearedNow = (normCurrent == null && currentAvatar == null && hadActiveAvatar);
            boolean reloadedSamePath = (normCurrent != null && normCurrent.equals(observedPath)
                && currentAvatar != null && currentAvatar != observedAvatarRef);

            if (pathChanged || clearedNow || reloadedSamePath) {
                observedPath = normCurrent;
                observedAvatarRef = currentAvatar;
                pendingChange = true;
                debounceCountdown = DEBOUNCE_TICKS;
            }
        } else {
            observedPath = normCurrent;
            observedAvatarRef = currentAvatar;
            hadActiveAvatar = true;
            pendingChange = false;
        }

        if (pendingChange && --debounceCountdown <= 0) {
            pendingChange = false;
            dispatchObservedChange(mc, observedPath, currentAvatar);
        }
    }

    private static void dispatchObservedChange(Minecraft mc, Path dir, Object loadedAvatar) {
        // 严格要求两者皆为 null 才判定为玩家在 Figura UI 主动清空
        if (dir == null && loadedAvatar == null) {
            if (!hadActiveAvatar) return;
            hadActiveAvatar = false;
            lastReportedRecipeHash = "";
            lastReportedPath = null;
            if (ClientPlayNetworking.canSend(ModPayloads.ClientAvatarChangedPayload.TYPE)) {
                ClientPlayNetworking.send(new ModPayloads.ClientAvatarChangedPayload(
                    "", "", "", 0L, true, false, Collections.emptyMap()));
            }
            return;
        }
        if (dir == null) return;

        if (!Files.isDirectory(dir) || !Files.exists(dir.resolve("avatar.json"))) return;
        // 门禁：仅当 Figura 确实成功编译加载且无脚本报错时才触发自动同步/自动上传，绝不上传损坏模型
        if (mc.player == null || !FiguraBridge.isAvatarHealthy(mc.player.getUUID())) {
            LOGGER.warn("[LuminaModels] Skipped auto-sync for {}: avatar is not healthy/loaded in Figura", dir);
            return;
        }
        hadActiveAvatar = true;

        CompletableFuture.runAsync(() -> {
            try {
                ClientBlobUploader.ScannedAvatar scanned = ClientBlobUploader.scanDirectory(dir);
                if (scanned.recipeHash().equalsIgnoreCase(lastReportedRecipeHash) && dir.equals(lastReportedPath)) {
                    return;
                }
                String modelId = dir.getFileName().toString();
                ClientBlobUploader.rememberScanned(modelId, scanned);
                if (!scanned.recipeHash().equalsIgnoreCase(lastReportedRecipeHash)) {
                    ClientPingBridge.clearLocalState();
                }
                lastReportedRecipeHash = scanned.recipeHash();
                lastReportedPath = dir;

                mc.execute(() -> {
                    if (ClientPlayNetworking.canSend(ModPayloads.ClientAvatarChangedPayload.TYPE)) {
                        ClientPlayNetworking.send(new ModPayloads.ClientAvatarChangedPayload(
                            modelId, scanned.displayName(), scanned.recipeHash(), scanned.compressedSize(),
                            false, false, scanned.files()));
                    }
                });
            } catch (Exception e) {
                LOGGER.warn("[LuminaModels] Failed to scan Figura UI selected avatar {}: {}", dir, e.toString());
            }
        });
    }

    public static void reset() {
        observedPath = null;
        observedAvatarRef = null;
        pendingChange = false;
        debounceCountdown = 0;
        lastReportedRecipeHash = "";
        lastReportedPath = null;
        hadActiveAvatar = false;
    }
}
