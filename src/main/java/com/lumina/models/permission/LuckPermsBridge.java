package com.lumina.models.permission;

import com.lumina.models.config.ModelConfig;
import net.minecraft.server.level.ServerPlayer;

import java.lang.reflect.Method;
import java.util.UUID;

/**
 * LuckPerms 反射判权桥接（无编译期依赖）。
 * 拆分普通使用权限（lumina.model.use）与管理/上传权限（lumina.model.admin）。
 */
public final class LuckPermsBridge {
    private LuckPermsBridge() {}

    /**
     * 检查玩家是否有权使用模型服务（面板、切换、检测、引导）：
     * 1. OP (permission level >= 2) 直接放行
     * 2. LuckPerms 权限节点 (默认 lumina.model.use) 或管理节点 (lumina.model.admin)
     * 3. LuckPerms 主分组或继承分组在 allowedGroups 白名单内 (支持 group.<name> 节点)
     */
    public static boolean hasUseAccess(ServerPlayer player) {
        if (player == null) return false;
        if (player.hasPermissions(2)) return true;

        ModelConfig cfg = ModelConfig.get();
        try {
            Object user = getLuckPermsUser(player.getUUID());
            if (user == null) return false;

            Object permData = getPermissionData(user);
            Method checkPerm = permData.getClass().getMethod("checkPermission", String.class);

            if (hasNode(permData, checkPerm, cfg.permissionNode)
                || hasNode(permData, checkPerm, cfg.adminPermissionNode)) {
                return true;
            }

            String primaryGroup = (String) user.getClass().getMethod("getPrimaryGroup").invoke(user);
            for (String g : cfg.allowedGroups) {
                if (g == null || g.isBlank()) continue;
                if (g.equalsIgnoreCase(primaryGroup)) return true;
                if (hasNode(permData, checkPerm, "group." + g.toLowerCase())) {
                    return true;
                }
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 检查玩家是否有管理/上传模型权限（/model upload、/model reload 等）：
     * 1. OP (permission level >= 2) 直接放行
     * 2. LuckPerms 管理节点 (默认 lumina.model.admin)
     */
    public static boolean hasAdminAccess(ServerPlayer player) {
        if (player == null) return false;
        if (player.hasPermissions(2)) return true;

        ModelConfig cfg = ModelConfig.get();
        try {
            Object user = getLuckPermsUser(player.getUUID());
            if (user == null) return false;

            Object permData = getPermissionData(user);
            Method checkPerm = permData.getClass().getMethod("checkPermission", String.class);
            return hasNode(permData, checkPerm, cfg.adminPermissionNode);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Object getLuckPermsUser(UUID uuid) throws Exception {
        Class<?> providerClass = Class.forName("net.luckperms.api.LuckPermsProvider");
        Object lp = providerClass.getMethod("get").invoke(null);
        Object userManager = lp.getClass().getMethod("getUserManager").invoke(lp);
        return userManager.getClass().getMethod("getUser", UUID.class).invoke(userManager, uuid);
    }

    private static Object getPermissionData(Object user) throws Exception {
        Object cachedData = user.getClass().getMethod("getCachedData").invoke(user);
        return cachedData.getClass().getMethod("getPermissionData").invoke(cachedData);
    }

    private static boolean hasNode(Object permData, Method checkPerm, String node) throws Exception {
        if (node == null || node.isBlank()) return false;
        Object tristate = checkPerm.invoke(permData, node);
        return Boolean.TRUE.equals(tristate.getClass().getMethod("asBoolean").invoke(tristate));
    }
}
