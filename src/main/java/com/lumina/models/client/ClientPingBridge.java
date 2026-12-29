package com.lumina.models.client;

import com.lumina.models.network.ModPayloads;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 客户端 Figura Ping 脏标记合并器与远端状态暂存回放桥（v2.2.0）。
 * - 状态型 Ping 采用 3 tick (150ms) 合并防抖窗口：高频连点时同 pingId 只发最后一次值；
 * - 一次性动作/音效 Ping（play/sfx/sound/emote/trigger/oneshot 前缀）直接实时转发，不进快照；
 * - 远端模型尚未编译完成时先暂存收到的状态 Ping，等 applyToPlayer 挂载完成后立即回放；
 * - 支持 /model refresh 兜底重推本机全部最新状态。
 */
public final class ClientPingBridge {
    private static final int COALESCE_TICKS = 3;
    private static final int MAX_PING_BYTES = 2048;

    /** 本机当前模型的所有状态型 Ping 最新值（供 /model refresh 兜底重推） */
    private static final Map<Integer, byte[]> LOCAL_STATE_CACHE = new ConcurrentHashMap<>();
    /** 合并窗口内待发送的脏状态 Ping */
    private static final Map<Integer, byte[]> DIRTY_STATE_PINGS = new ConcurrentHashMap<>();
    /** 远端模型尚未编译完成时暂存的 Ping：targetUuid -> (pingId -> data) */
    private static final Map<UUID, Map<Integer, byte[]>> PENDING_REMOTE = new ConcurrentHashMap<>();

    private static int coalesceCountdown;

    private ClientPingBridge() {}

    /** 由 FiguraNetworkStuffMixin 在 NetworkStuff.sendPing 处回调。 */
    public static void onLocalPingSent(int pingId, byte[] data) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null || mc.level == null) return;
        if (!ClientPlayNetworking.canSend(ModPayloads.PingC2SPayload.TYPE)) return;

        byte[] copy = data == null ? new byte[0] : Arrays.copyOf(data, Math.min(data.length, MAX_PING_BYTES));
        String fnName = FiguraBridge.getLocalPingName(mc.player.getUUID(), pingId);
        boolean stateful = isStatefulPing(fnName);

        if (!stateful) {
            ClientPlayNetworking.send(new ModPayloads.PingC2SPayload(pingId, false, copy));
            return;
        }

        LOCAL_STATE_CACHE.put(pingId, copy);
        DIRTY_STATE_PINGS.put(pingId, copy);
        if (coalesceCountdown <= 0) {
            coalesceCountdown = COALESCE_TICKS;
        }
    }

    public static void tick() {
        if (DIRTY_STATE_PINGS.isEmpty()) return;
        if (--coalesceCountdown > 0) return;

        if (!ClientPlayNetworking.canSend(ModPayloads.PingC2SPayload.TYPE)) {
            DIRTY_STATE_PINGS.clear();
            return;
        }

        Map<Integer, byte[]> batch = new LinkedHashMap<>(DIRTY_STATE_PINGS);
        DIRTY_STATE_PINGS.clear();
        for (Map.Entry<Integer, byte[]> e : batch.entrySet()) {
            ClientPlayNetworking.send(new ModPayloads.PingC2SPayload(e.getKey(), true, e.getValue()));
        }
    }

    public static void onRemotePing(UUID senderUuid, int pingId, byte[] data) {
        if (senderUuid == null) return;
        if (!FiguraBridge.runPing(senderUuid, pingId, data)) {
            PENDING_REMOTE.computeIfAbsent(senderUuid, k -> new ConcurrentHashMap<>())
                .put(pingId, data == null ? new byte[0] : data);
        }
    }

    public static void onRemoteSnapshot(UUID senderUuid, Map<Integer, byte[]> states) {
        if (senderUuid == null || states == null || states.isEmpty()) return;
        for (Map.Entry<Integer, byte[]> e : states.entrySet()) {
            onRemotePing(senderUuid, e.getKey(), e.getValue());
        }
    }

    /** 远端模型编译并挂载完成后，立即回放暂存的状态 Ping。 */
    public static void flushPendingFor(UUID remoteUuid) {
        if (remoteUuid == null) return;
        Map<Integer, byte[]> pending = PENDING_REMOTE.remove(remoteUuid);
        if (pending == null || pending.isEmpty()) return;
        for (Map.Entry<Integer, byte[]> e : pending.entrySet()) {
            FiguraBridge.runPing(remoteUuid, e.getKey(), e.getValue());
        }
    }

    public static void clearRemotePending(UUID remoteUuid) {
        if (remoteUuid != null) PENDING_REMOTE.remove(remoteUuid);
    }

    /** 本机切换模型或恢复原版时清空旧模型的本地状态缓存。 */
    public static void clearLocalState() {
        LOCAL_STATE_CACHE.clear();
        DIRTY_STATE_PINGS.clear();
        coalesceCountdown = 0;
    }

    /** 响应 /model refresh：重扫自身本地模型并重推所有状态型 Ping 到服务端。 */
    public static void onRefreshRequest(boolean forceSelfRescan) {
        if (forceSelfRescan) {
            FiguraSelectionWatcher.forceRescan();
        }
        if (ClientPlayNetworking.canSend(ModPayloads.PingC2SPayload.TYPE) && !LOCAL_STATE_CACHE.isEmpty()) {
            for (Map.Entry<Integer, byte[]> e : LOCAL_STATE_CACHE.entrySet()) {
                ClientPlayNetworking.send(new ModPayloads.PingC2SPayload(e.getKey(), true, e.getValue()));
            }
        }
    }

    public static void reset() {
        LOCAL_STATE_CACHE.clear();
        DIRTY_STATE_PINGS.clear();
        PENDING_REMOTE.clear();
        coalesceCountdown = 0;
    }

    /** 根据 Lua ping 函数名区分一次性事件（不存快照）与持久状态（存快照并合并防抖）。 */
    private static boolean isStatefulPing(String fnName) {
        if (fnName == null || fnName.isBlank()) return true;
        String lower = fnName.toLowerCase(Locale.ROOT);
        return !(lower.startsWith("play")
            || lower.startsWith("sfx")
            || lower.startsWith("sound")
            || lower.startsWith("emote")
            || lower.startsWith("trigger")
            || lower.startsWith("oneshot"));
    }
}
