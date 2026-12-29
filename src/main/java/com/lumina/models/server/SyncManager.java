package com.lumina.models.server;

import com.lumina.models.config.ConsentStore;
import com.lumina.models.config.ModelConfig;
import com.lumina.models.network.ModPayloads;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 服务端跨玩家模型同步与会话生命周期管理（v2.1.0）。
 * 统一调度：可信树形库模型（不参与 2 级屏蔽）+ 选项 B 自动同步模型（遵守 2 级上限与稀疏有向放行图）。
 */
public final class SyncManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaModels");
    private static final int INITIAL_DELAY_TICKS = 20;
    private static final int MAX_RETRIES = 4;

    private static final Map<UUID, ModPayloads.CheckReportPayload> CLIENT_REPORTS = new ConcurrentHashMap<>();
    /** uuid -> [剩余 tick, 已重试次数] */
    private static final Map<UUID, int[]> JOIN_SYNC = new ConcurrentHashMap<>();

    private SyncManager() {}

    public static ModPayloads.CheckReportPayload getClientReport(UUID uuid) {
        return CLIENT_REPORTS.get(uuid);
    }

    public static void onJoin(ServerPlayer player) {
        JOIN_SYNC.put(player.getUUID(), new int[]{INITIAL_DELAY_TICKS, 0});
    }

    public static void onDisconnect(MinecraftServer server, ServerPlayer player) {
        UUID uuid = player.getUUID();
        CLIENT_REPORTS.remove(uuid);
        JOIN_SYNC.remove(uuid);
        UploadManager.onDisconnect(uuid);
        BlobUploadManager.onDisconnect(uuid);
        AutoSyncRegistry.remove(uuid);
        PingStateManager.clearState(uuid);

        ModPayloads.PlayerClearPayload clear = new ModPayloads.PlayerClearPayload(uuid.toString());
        for (ServerPlayer other : server.getPlayerList().getPlayers()) {
            if (other.getUUID().equals(uuid)) continue;
            if (ServerPlayNetworking.canSend(other, ModPayloads.PlayerClearPayload.TYPE)) {
                ServerPlayNetworking.send(other, clear);
            }
        }
    }

    public static void onCheckReport(ServerPlayer player, ModPayloads.CheckReportPayload payload) {
        CLIENT_REPORTS.put(player.getUUID(), payload);

        if (payload.showGuiReport()) {
            OnboardingGuide.sendDetailedCheckReport(player, payload);
        } else if (ModelConfig.get().notifyOnJoinMissingMods) {
            OnboardingGuide.sendAutoOnboarding(player, payload);
        }
    }

    public static void tickJoinSync(MinecraftServer server) {
        if (JOIN_SYNC.isEmpty()) return;
        Iterator<Map.Entry<UUID, int[]>> it = JOIN_SYNC.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, int[]> entry = it.next();
            int[] state = entry.getValue();
            if (--state[0] > 0) continue;

            ServerPlayer player = server.getPlayerList().getPlayer(entry.getKey());
            if (player == null) {
                it.remove();
                continue;
            }
            if (!ServerPlayNetworking.canSend(player, ModPayloads.ModelSyncPayload.TYPE) && state[1] < MAX_RETRIES) {
                state[1]++;
                state[0] = INITIAL_DELAY_TICKS;
                continue;
            }
            it.remove();
            try {
                sendInitialSync(server, player);
            } catch (Exception e) {
                LOGGER.error("[LuminaModels] initial sync failed for " + entry.getKey(), e);
            }
        }
    }

    private static void sendInitialSync(MinecraftServer server, ServerPlayer player) {
        boolean canCheck = ServerPlayNetworking.canSend(player, ModPayloads.CheckRequestPayload.TYPE);
        boolean canReceive = ServerPlayNetworking.canSend(player, ModPayloads.ModelSyncPayload.TYPE);

        if (canCheck) {
            ServerPlayNetworking.send(player, new ModPayloads.CheckRequestPayload(false));
            // 进服简短功能提示：告知可用 /model consent 管理超 2 级上限玩家的自动加载放行/收回
            MutableComponent consentBtn = Component.literal(" [/model consent] ").withStyle(style -> style
                .withColor(ChatFormatting.AQUA).withUnderlined(true)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/model consent"))
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                    Component.literal("查看超出自动加载上限的玩家列表并一键放行或收回权限"))));
            player.sendSystemMessage(Component.literal("[LuminaModels] 已连接！可使用")
                .withStyle(ChatFormatting.GRAY)
                .append(consentBtn)
                .append(Component.literal("查看并放行/收回超限玩家的自动模型加载权限。").withStyle(ChatFormatting.GRAY)));
            MutableComponent listBtn = Component.literal("点击查看模型资源列表").withStyle(style -> style
                .withColor(ChatFormatting.GREEN).withUnderlined(true)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/model"))
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                    Component.literal("打开 Lumina 树形模型切换面板 (/model)"))));
            player.sendSystemMessage(listBtn);
        } else if (ModelConfig.get().notifyOnJoinMissingMods) {
            OnboardingGuide.sendAutoOnboarding(player, null);
        }

        int sent = 0;
        if (canReceive) {
            for (ServerPlayer online : server.getPlayerList().getPlayers()) {
                if (online.getUUID().equals(player.getUUID())) continue;
                if (syncTargetToViewer(online, player, false)) {
                    sent++;
                }
            }
        }

        // 将新人自己已选的持久化可信模型广播给全服在线玩家
        syncPlayerToAll(server, player);

        LOGGER.info("[LuminaModels] initial sync for {}: canReceive={}, {} online peer(s)",
            player.getGameProfile().getName(), canReceive, sent);
    }

    /** 判断 viewer 是否有权查看 target 当前的模型（遵守可信库放行 + 2级上限与稀疏放行图）。 */
    public static boolean canViewerSeeTargetModel(ServerPlayer target, ServerPlayer viewer) {
        if (target == null || viewer == null) return false;
        UUID targetUuid = target.getUUID();
        UUID viewerUuid = viewer.getUUID();
        if (viewerUuid.equals(targetUuid)) return true;

        String catalogRef = ModelConfig.SELECTIONS.get(targetUuid);
        if (catalogRef != null && !catalogRef.isBlank()) {
            return true;
        }
        AutoSyncRegistry.ActiveAutoModel auto = AutoSyncRegistry.get(targetUuid);
        if (auto != null) {
            return !auto.isOverTier2() || ConsentStore.isAllowed(viewerUuid, targetUuid);
        }
        return false;
    }

    /** 兜底刷新：刷新请求者自身到服务端，同时刷新所有在线/可见玩家的模型与状态快照给请求者。 */
    public static int refreshForPlayer(MinecraftServer server, ServerPlayer player) {
        int peers = 0;
        for (ServerPlayer online : server.getPlayerList().getPlayers()) {
            if (online.getUUID().equals(player.getUUID())) continue;
            if (syncTargetToViewer(online, player, true)) {
                peers++;
                PingStateManager.sendSnapshotToViewer(online, player);
            }
        }
        syncPlayerToAll(server, player);
        if (ServerPlayNetworking.canSend(player, ModPayloads.RefreshRequestPayload.TYPE)) {
            ServerPlayNetworking.send(player, new ModPayloads.RefreshRequestPayload(true));
        }
        return peers;
    }

    /** 把 target 当前生效的模型（可信库优先，其次自动同步）按权限/分级规则推送给全服在线玩家。 */
    public static void syncPlayerToAll(MinecraftServer server, ServerPlayer target) {
        for (ServerPlayer viewer : server.getPlayerList().getPlayers()) {
            syncTargetToViewer(target, viewer, true);
        }
    }

    /**
     * 核心同步判定：
     * 1. 可信树形库模型（ModelConfig.SELECTIONS）：不参与 2 级屏蔽判定，全服直接加载；
     * 2. 自动同步模型（AutoSyncRegistry）：
     *    - <= 2 级上限：全自动加载（即使此前被屏蔽，切回合规模型也会静默加载）；
     *    - (2 级上限, 1 级上限]：仅当 viewer 显式放行（ConsentStore）或 viewer==target 时加载，否则自动回退为屏蔽（发 PlayerClear）。
     */
    public static boolean syncTargetToViewer(ServerPlayer target, ServerPlayer viewer, boolean clearWhenBlocked) {
        UUID targetUuid = target.getUUID();
        UUID viewerUuid = viewer.getUUID();

        // 1. 检查可信库选择
        String catalogRef = ModelConfig.SELECTIONS.get(targetUuid);
        if (catalogRef != null && !catalogRef.isBlank()) {
            ModelConfig.ResolvedVariant rv = ModelConfig.get().findVariant(catalogRef);
            if (rv != null) {
                return sendVariantToViewer(targetUuid, rv, viewer);
            }
            ModelConfig.ModelEntry legacy = ModelConfig.get().findModel(catalogRef);
            if (legacy != null) {
                if (ServerPlayNetworking.canSend(viewer, ModPayloads.ModelSyncPayload.TYPE)) {
                    ServerPlayNetworking.send(viewer, buildSyncPayload(targetUuid, legacy));
                    return true;
                }
                return false;
            }
        }

        // 2. 检查选项 B 自动同步模型
        AutoSyncRegistry.ActiveAutoModel auto = AutoSyncRegistry.get(targetUuid);
        if (auto != null) {
            boolean allowed = viewerUuid.equals(targetUuid)
                || !auto.isOverTier2()
                || ConsentStore.isAllowed(viewerUuid, targetUuid);
            if (allowed) {
                if (ServerPlayNetworking.canSend(viewer, ModPayloads.RecipeSyncPayload.TYPE)) {
                    ServerPlayNetworking.send(viewer, new ModPayloads.RecipeSyncPayload(
                        targetUuid.toString(), auto.modelKey(), auto.recipeHash(),
                        ModelConfig.get().getBlobBaseUrl(), auto.files()));
                    return true;
                }
                return false;
            } else {
                // 超 2 级上限且未被 viewer 放行：自动回退到屏蔽状态
                if (clearWhenBlocked && !viewerUuid.equals(targetUuid)
                    && ServerPlayNetworking.canSend(viewer, ModPayloads.PlayerClearPayload.TYPE)) {
                    ServerPlayNetworking.send(viewer, new ModPayloads.PlayerClearPayload(targetUuid.toString()));
                }
                return false;
            }
        }

        // 3. 既无目录模型也无自动同步模型：若需要则清空远端
        if (clearWhenBlocked && !viewerUuid.equals(targetUuid)
            && ServerPlayNetworking.canSend(viewer, ModPayloads.PlayerClearPayload.TYPE)) {
            ServerPlayNetworking.send(viewer, new ModPayloads.PlayerClearPayload(targetUuid.toString()));
        }
        return false;
    }

    private static boolean sendVariantToViewer(UUID targetUuid, ModelConfig.ResolvedVariant rv, ServerPlayer viewer) {
        ModelConfig.VariantEntry v = rv.variant();
        if (v.isBlobBased()) {
            if (ServerPlayNetworking.canSend(viewer, ModPayloads.RecipeSyncPayload.TYPE)) {
                ServerPlayNetworking.send(viewer, new ModPayloads.RecipeSyncPayload(
                    targetUuid.toString(), rv.fullKey(), v.recipeHash,
                    ModelConfig.get().getBlobBaseUrl(), v.files));
                return true;
            }
            return false;
        }
        if (v.file != null && !v.file.isBlank()
            && ServerPlayNetworking.canSend(viewer, ModPayloads.ModelSyncPayload.TYPE)) {
            ModelConfig.ModelEntry fake = new ModelConfig.ModelEntry(v.id, v.name, v.file, v.sha256);
            ServerPlayNetworking.send(viewer, buildSyncPayload(targetUuid, fake));
            return true;
        }
        return false;
    }

    public static ModPayloads.ModelSyncPayload buildSyncPayload(UUID playerUuid, ModelConfig.ModelEntry entry) {
        String url = ModelConfig.get().getModelUrl(entry);
        String sha256 = ModelConfig.getModelHash(entry);
        return new ModPayloads.ModelSyncPayload(playerUuid.toString(), entry.id, url, sha256);
    }

    public static void broadcastModelSync(MinecraftServer server, UUID uuid, ModelConfig.ModelEntry entry) {
        ModPayloads.ModelSyncPayload payload = buildSyncPayload(uuid, entry);
        int sent = broadcastPayload(server, payload);
        LOGGER.info("[LuminaModels] broadcast '{}' of {} to {} client(s)", entry.id, uuid, sent);
    }

    public static void broadcastClearModel(MinecraftServer server, UUID uuid) {
        ModPayloads.ModelSyncPayload payload = new ModPayloads.ModelSyncPayload(uuid.toString(), "", "", "");
        int sent = broadcastPayload(server, payload);
        LOGGER.info("[LuminaModels] broadcast 'none' of {} to {} client(s)", uuid, sent);
    }

    public static int resyncAllOnline(MinecraftServer server) {
        int count = 0;
        for (ServerPlayer online : server.getPlayerList().getPlayers()) {
            if (ModelConfig.SELECTIONS.containsKey(online.getUUID()) || AutoSyncRegistry.get(online.getUUID()) != null) {
                syncPlayerToAll(server, online);
                count++;
            }
        }
        return count;
    }

    public static void broadcastHotReload(MinecraftServer server, ModelConfig.ModelEntry updatedEntry) {
        if (updatedEntry == null) return;
        for (ServerPlayer online : server.getPlayerList().getPlayers()) {
            String sel = ModelConfig.SELECTIONS.get(online.getUUID());
            if (updatedEntry.id.equalsIgnoreCase(sel)) {
                broadcastModelSync(server, online.getUUID(), updatedEntry);
            }
        }
    }

    private static int broadcastPayload(MinecraftServer server, ModPayloads.ModelSyncPayload payload) {
        int sent = 0;
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (ServerPlayNetworking.canSend(p, ModPayloads.ModelSyncPayload.TYPE)) {
                ServerPlayNetworking.send(p, payload);
                sent++;
            }
        }
        return sent;
    }
}
