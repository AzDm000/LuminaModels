package com.lumina.models.server;

import com.lumina.models.network.ModPayloads;
import net.fabricmc.fabric.api.networking.v1.PlayerLookup;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 服务端 Figura 状态快照与 AOI 可见性按需转发管理器（v2.2.0）。
 * - 仅向 PlayerLookup.tracking(sender) 中的同维度可视范围内玩家转发 Ping；
 * - 维护每个玩家的状态型 Ping 快照，在 START_TRACKING / 放行 / /model refresh 时一次性补发；
 * - 切换模型、清空外观或断线时立即清空旧快照，防止 pingId 错位。
 */
public final class PingStateManager {
    private static final int MAX_PING_SLOTS_PER_PLAYER = 128;
    private static final int MAX_PING_BYTES = 2048;
    private static final int MAX_PINGS_PER_SECOND = 32;

    /** ownerUuid -> (pingId -> latestBytes) */
    private static final Map<UUID, Map<Integer, byte[]>> SNAPSHOTS = new ConcurrentHashMap<>();
    /** ownerUuid -> [windowSecond, countInWindow] */
    private static final Map<UUID, long[]> RATE = new ConcurrentHashMap<>();

    private PingStateManager() {}

    public static void onPingFromClient(ServerPlayer sender, ModPayloads.PingC2SPayload payload) {
        if (sender == null) return;
        byte[] data = payload.data();
        if (data == null || data.length > MAX_PING_BYTES) return;
        if (!allowRate(sender.getUUID())) return;

        UUID senderUuid = sender.getUUID();
        if (payload.stateful()) {
            Map<Integer, byte[]> map = SNAPSHOTS.computeIfAbsent(senderUuid, k -> new ConcurrentHashMap<>());
            if (map.size() < MAX_PING_SLOTS_PER_PLAYER || map.containsKey(payload.pingId())) {
                map.put(payload.pingId(), data);
            }
        }

        // AOI 可见性按需转发：仅推送给当前正在追踪 sender 实体的同维度可见玩家
        ModPayloads.PingS2CPayload forward = new ModPayloads.PingS2CPayload(
            senderUuid.toString(), payload.pingId(), data);
        for (ServerPlayer viewer : PlayerLookup.tracking(sender)) {
            if (viewer.getUUID().equals(senderUuid)) continue;
            if (!SyncManager.canViewerSeeTargetModel(sender, viewer)) continue;
            if (ServerPlayNetworking.canSend(viewer, ModPayloads.PingS2CPayload.TYPE)) {
                ServerPlayNetworking.send(viewer, forward);
            }
        }
    }

    /** 当 viewer 开始追踪 target 实体（新进服 / 切维度 / 走近进入视野）时，按需补发状态快照。 */
    public static void onStartTracking(Entity trackedEntity, ServerPlayer viewer) {
        if (!(trackedEntity instanceof ServerPlayer target)) return;
        if (target.getUUID().equals(viewer.getUUID())) return;
        sendSnapshotToViewer(target, viewer);
    }

    public static void sendSnapshotToViewer(ServerPlayer target, ServerPlayer viewer) {
        if (target == null || viewer == null || target.getUUID().equals(viewer.getUUID())) return;
        if (!SyncManager.canViewerSeeTargetModel(target, viewer)) return;
        if (!ServerPlayNetworking.canSend(viewer, ModPayloads.PingSnapshotPayload.TYPE)) return;

        Map<Integer, byte[]> map = SNAPSHOTS.get(target.getUUID());
        if (map == null || map.isEmpty()) return;

        Map<Integer, byte[]> copy = new LinkedHashMap<>(map);
        ServerPlayNetworking.send(viewer, new ModPayloads.PingSnapshotPayload(target.getUUID().toString(), copy));
    }

    /** 切换模型、恢复原版或断线时必须清空旧模型的状态快照。 */
    public static void clearState(UUID uuid) {
        if (uuid == null) return;
        SNAPSHOTS.remove(uuid);
        RATE.remove(uuid);
    }

    private static boolean allowRate(UUID uuid) {
        long sec = System.currentTimeMillis() / 1000L;
        long[] bucket = RATE.computeIfAbsent(uuid, k -> new long[]{sec, 0L});
        synchronized (bucket) {
            if (bucket[0] != sec) {
                bucket[0] = sec;
                bucket[1] = 1L;
                return true;
            }
            if (bucket[1] >= MAX_PINGS_PER_SECOND) {
                return false;
            }
            bucket[1]++;
            return true;
        }
    }
}
