package com.lumina.models.server;

import com.lumina.models.config.ModelConfig;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 选项 B 全自动同步注册表（完全独立于 config.json 公共树形模型列表）。
 * 记录在线玩家当前通过 Figura UI 选中的个人模型及其体积分级状态。
 */
public final class AutoSyncRegistry {
    public record ActiveAutoModel(
        UUID ownerUuid,
        String modelKey,
        String displayName,
        String recipeHash,
        long compressedSize,
        Map<String, String> files
    ) {
        public boolean isOverTier2() {
            return compressedSize > ModelConfig.get().tier2AutoSyncMaxBytes;
        }
    }

    private static final Map<UUID, ActiveAutoModel> ACTIVE = new ConcurrentHashMap<>();

    private AutoSyncRegistry() {}

    public static void put(UUID uuid, String modelKey, String displayName, String recipeHash,
                           long compressedSize, Map<String, String> files) {
        ACTIVE.put(uuid, new ActiveAutoModel(
            uuid, modelKey, displayName, recipeHash, compressedSize,
            Collections.unmodifiableMap(new LinkedHashMap<>(files))));
    }

    public static ActiveAutoModel get(UUID uuid) {
        return ACTIVE.get(uuid);
    }

    public static ActiveAutoModel remove(UUID uuid) {
        return ACTIVE.remove(uuid);
    }

    /** 返回当前所有在线且模型体积在 (2级上限, 1级上限] 区间内的玩家记录（供 /model consent 展示）。 */
    public static List<ActiveAutoModel> listOverTier2Models() {
        List<ActiveAutoModel> out = new ArrayList<>();
        for (ActiveAutoModel m : ACTIVE.values()) {
            if (m.isOverTier2()) {
                out.add(m);
            }
        }
        return out;
    }
}
