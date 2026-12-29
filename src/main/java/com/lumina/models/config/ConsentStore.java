package com.lumina.models.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 稀疏有向放行图持久化（consent.json）。
 * 默认对超出 2 级上限但未超出 1 级上限的自动同步模型采取“拒绝/屏蔽”策略，
 * 仅持久化显式放行的有向边 (viewer -> allowedTargets)。
 * - 放行：添加边 viewer -> target；
 * - 收回/拒绝：移除边 viewer -> target；
 * - 当 target 切回可信列表模型或 <= 2 级上限模型时，判定自动放行（不受此图屏蔽）；
 * - 当 target 再次切回超 2 级上限模型时，自动回退到此图判定。
 */
public final class ConsentStore {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaModels");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONSENT_FILE = ModelConfig.dir().resolve("consent.json");

    /** viewerUuid -> allowed targetUuids (稀疏集合) */
    private static final Map<UUID, Set<UUID>> ALLOWED = new ConcurrentHashMap<>();

    private ConsentStore() {}

    public static void load() {
        ALLOWED.clear();
        if (!Files.exists(CONSENT_FILE)) return;
        try {
            String json = Files.readString(CONSENT_FILE, StandardCharsets.UTF_8);
            Type type = new TypeToken<Map<String, List<String>>>() {}.getType();
            Map<String, List<String>> raw = GSON.fromJson(json, type);
            if (raw != null) {
                for (Map.Entry<String, List<String>> e : raw.entrySet()) {
                    try {
                        UUID viewer = UUID.fromString(e.getKey());
                        Set<UUID> targets = ConcurrentHashMap.newKeySet();
                        if (e.getValue() != null) {
                            for (String t : e.getValue()) {
                                try {
                                    targets.add(UUID.fromString(t));
                                } catch (IllegalArgumentException ignored) {}
                            }
                        }
                        if (!targets.isEmpty()) {
                            ALLOWED.put(viewer, targets);
                        }
                    } catch (IllegalArgumentException ignored) {}
                }
            }
        } catch (Exception e) {
            LOGGER.error("[LuminaModels] Failed to load consent.json", e);
        }
    }

    public static synchronized void save() {
        try {
            Files.createDirectories(ModelConfig.dir());
            Map<String, List<String>> out = new LinkedHashMap<>();
            for (Map.Entry<UUID, Set<UUID>> e : ALLOWED.entrySet()) {
                if (e.getValue().isEmpty()) continue;
                List<String> list = new ArrayList<>();
                for (UUID t : e.getValue()) list.add(t.toString());
                out.put(e.getKey().toString(), list);
            }
            Files.writeString(CONSENT_FILE, GSON.toJson(out), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.error("[LuminaModels] Failed to save consent.json", e);
        }
    }

    public static boolean isAllowed(UUID viewer, UUID target) {
        if (viewer == null || target == null) return false;
        if (viewer.equals(target)) return true;
        Set<UUID> set = ALLOWED.get(viewer);
        return set != null && set.contains(target);
    }

    public static boolean allow(UUID viewer, UUID target) {
        if (viewer == null || target == null || viewer.equals(target)) return false;
        boolean added = ALLOWED.computeIfAbsent(viewer, k -> ConcurrentHashMap.newKeySet()).add(target);
        if (added) save();
        return added;
    }

    public static boolean revoke(UUID viewer, UUID target) {
        if (viewer == null || target == null) return false;
        Set<UUID> set = ALLOWED.get(viewer);
        if (set == null) return false;
        boolean removed = set.remove(target);
        if (set.isEmpty()) ALLOWED.remove(viewer);
        if (removed) save();
        return removed;
    }

    public static Set<UUID> getAllowedTargets(UUID viewer) {
        Set<UUID> set = ALLOWED.get(viewer);
        return set == null ? Collections.emptySet() : Collections.unmodifiableSet(set);
    }
}
