package com.lumina.models.client;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Figura 0.1.6 反射桥接层（零编译依赖、零 Mixin）。
 * 集中封装 5 条底层铁律所需的 Figura 内部调用。
 */
public final class FiguraBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaModelsClient");

    private static Class<?> cAvatarManager;
    private static Class<?> cUserData;
    private static Class<?> cLocalAvatarLoader;
    private static Method mSetAvatar;
    private static Method mClearAvatars;
    private static Method mLoadLocalAvatar;
    private static Method mGetLoadedAvatar;
    private static Method mLoadAvatar;
    private static Method mGetMainAvatar;
    private static Method mResetWatchKeys;
    private static Method mGetLastLoadedPath;
    private static Method mRunPing;
    private static Field fLuaRuntime;
    private static Field fRuntimePing;
    private static Method mPingGetName;
    private static Field fAvatarNbt;
    private static Field fAvatarName;
    private static Field fAvatarLoaded;
    private static Field fAvatarScriptError;
    private static Field fAvatarErrorText;
    private static Field fAvatarComplexity;
    private static Field fInstructionsMax;
    private static Method mPermissionGet;
    private static Method mSetCategory;
    private static Class<?> cPermissionCategory;
    private static Field fCategories;
    private static Field fLoadedUsers;
    private static Field fFetchedUsers;
    private static boolean reflectionFailed;

    private FiguraBridge() {}

    public static boolean isAvailable() {
        return FabricLoader.getInstance().isModLoaded("figura") && init();
    }

    public static boolean init() {
        if (mSetAvatar != null) return true;
        if (reflectionFailed) return false;
        try {
            cAvatarManager = Class.forName("org.figuramc.figura.avatar.AvatarManager");
            cUserData = Class.forName("org.figuramc.figura.avatar.UserData");
            cLocalAvatarLoader = Class.forName("org.figuramc.figura.avatar.local.LocalAvatarLoader");
            Class<?> cAvatar = Class.forName("org.figuramc.figura.avatar.Avatar");

            mSetAvatar = cAvatarManager.getMethod("setAvatar", UUID.class, CompoundTag.class);
            mClearAvatars = cAvatarManager.getMethod("clearAvatars", UUID.class);
            mLoadLocalAvatar = cAvatarManager.getMethod("loadLocalAvatar", Path.class);
            mGetLoadedAvatar = cAvatarManager.getMethod("getLoadedAvatar", UUID.class);
            mLoadAvatar = cLocalAvatarLoader.getMethod("loadAvatar", Path.class, cUserData);
            mGetMainAvatar = cUserData.getMethod("getMainAvatar");
            try {
                mResetWatchKeys = cLocalAvatarLoader.getMethod("resetWatchKeys");
            } catch (Throwable ignored) {
                mResetWatchKeys = null;
            }
            try {
                mGetLastLoadedPath = cLocalAvatarLoader.getMethod("getLastLoadedPath");
            } catch (Throwable ignored) {
                mGetLastLoadedPath = null;
            }

            try {
                mRunPing = cAvatar.getMethod("runPing", int.class, byte[].class);
                fLuaRuntime = cAvatar.getField("luaRuntime");
                Class<?> cRuntime = Class.forName("org.figuramc.figura.lua.FiguraLuaRuntime");
                fRuntimePing = cRuntime.getField("ping");
                Class<?> cPingApi = Class.forName("org.figuramc.figura.lua.api.ping.PingAPI");
                mPingGetName = cPingApi.getMethod("getName", int.class);
            } catch (Throwable ignored) {
                mRunPing = null;
            }
            fAvatarNbt = cAvatar.getField("nbt");
            fAvatarName = cAvatar.getField("name");
            fAvatarLoaded = cAvatar.getField("loaded");
            fAvatarScriptError = cAvatar.getField("scriptError");
            fAvatarErrorText = cAvatar.getField("errorText");
            fAvatarComplexity = cAvatar.getField("complexity");
            Class<?> cInstructions = Class.forName("org.figuramc.figura.avatar.Avatar$Instructions");
            fInstructionsMax = cInstructions.getField("max");

            Class<?> cPermissionManager = Class.forName("org.figuramc.figura.permissions.PermissionManager");
            mPermissionGet = cPermissionManager.getMethod("get", UUID.class);
            fCategories = cPermissionManager.getField("CATEGORIES");
            cPermissionCategory = Class.forName("org.figuramc.figura.permissions.Permissions$Category");
            Class<?> cCategoryPack = Class.forName("org.figuramc.figura.permissions.PermissionPack$CategoryPermissionPack");
            mSetCategory = Class.forName("org.figuramc.figura.permissions.PermissionPack")
                .getMethod("setCategory", cCategoryPack);

            try {
                fFetchedUsers = cAvatarManager.getDeclaredField("FETCHED_USERS");
                fFetchedUsers.setAccessible(true);
            } catch (Throwable ignored) {
                fFetchedUsers = null;
            }
            try {
                fLoadedUsers = cAvatarManager.getDeclaredField("LOADED_USERS");
                fLoadedUsers.setAccessible(true);
            } catch (Throwable ignored) {
                fLoadedUsers = null;
            }
            return true;
        } catch (Throwable t) {
            reflectionFailed = true;
            LOGGER.error("[LuminaModels] Figura API mismatch, model sync disabled", t);
            return false;
        }
    }

    public static void loadLocalAvatar(Path dir) throws Throwable {
        if (!init()) return;
        mLoadLocalAvatar.invoke(null, dir);
    }

    public static Object createDetachedUserData(UUID dummyUuid) throws Throwable {
        if (!init()) return null;
        return cUserData.getConstructor(UUID.class).newInstance(dummyUuid);
    }

    public static void compileFolderInto(Path dir, Object userData) throws Throwable {
        if (!init()) return;
        mLoadAvatar.invoke(null, dir, userData);
    }

    public static Object getMainAvatar(Object userData) throws Throwable {
        if (!init() || userData == null) return null;
        return mGetMainAvatar.invoke(userData);
    }

    public static CompoundTag getAvatarNbt(Object avatar) throws Throwable {
        if (!init() || avatar == null) return null;
        return (CompoundTag) fAvatarNbt.get(avatar);
    }

    public static Object getLoadedAvatar(UUID uuid) throws Throwable {
        if (!init()) return null;
        return mGetLoadedAvatar.invoke(null, uuid);
    }

    public static void setAvatar(UUID uuid, CompoundTag nbt) throws Throwable {
        if (!init()) return;
        mSetAvatar.invoke(null, uuid, nbt);
    }

    public static void clearAvatars(UUID uuid) throws Throwable {
        if (!init()) return;
        mClearAvatars.invoke(null, uuid);
    }

    /** 铁律 4：将远端托管玩家权限组提升到 Permissions.Category.MAX，避免大模型脚本在 init 阶段超限。 */
    public static void grantMaxPermissions(UUID uuid) {
        if (!init() || mPermissionGet == null || mSetCategory == null) return;
        try {
            Object pack = mPermissionGet.invoke(null, uuid);
            Object category = null;
            for (Object constant : cPermissionCategory.getEnumConstants()) {
                if (constant instanceof Enum<?> e && "MAX".equals(e.name())) {
                    category = constant;
                    break;
                }
            }
            if (category == null) return;
            Object categoryPack = ((Map<?, ?>) fCategories.get(null)).get(category);
            if (categoryPack != null) {
                mSetCategory.invoke(pack, categoryPack);
            }
        } catch (Throwable t) {
            LOGGER.warn("[LuminaModels] grantMaxPermissions failed for {}: {}", uuid, t.toString());
        }
    }

    /** 铁律 3：将 UUID 写入 AvatarManager.FETCHED_USERS，防止官方后端空回执反清注入的远端模型。 */
    public static void markFetched(UUID uuid) {
        if (!init() || fFetchedUsers == null) return;
        try {
            Object value = fFetchedUsers.get(null);
            if (value instanceof Set<?> set) {
                @SuppressWarnings("unchecked")
                Set<UUID> uuids = (Set<UUID>) set;
                uuids.add(uuid);
            }
        } catch (Throwable ignored) {
        }
    }

    public static Path getLastLoadedPath() {
        if (!init() || mGetLastLoadedPath == null) return null;
        try {
            Object val = mGetLastLoadedPath.invoke(null);
            return val instanceof Path p ? p : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 检查指定玩家的 Avatar 是否已在 Figura 中成功编译且无脚本报错（防上传损坏模型）。 */
    public static boolean isAvatarHealthy(UUID uuid) {
        if (!init() || uuid == null) return false;
        try {
            Object avatar = mGetLoadedAvatar.invoke(null, uuid);
            if (avatar == null) return false;
            if (!fAvatarLoaded.getBoolean(avatar)) return false;
            if (fAvatarNbt.get(avatar) == null) return false;
            if (fAvatarScriptError.getBoolean(avatar)) return false;
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 在指定玩家已加载的 Avatar 上执行 Figura runPing(id, data)；若 Avatar 尚未就绪返回 false。 */
    public static boolean runPing(UUID uuid, int pingId, byte[] data) {
        if (!init() || mRunPing == null || uuid == null) return false;
        try {
            Object avatar = mGetLoadedAvatar.invoke(null, uuid);
            if (avatar == null) return false;
            if (!fAvatarLoaded.getBoolean(avatar)) return false;
            mRunPing.invoke(avatar, pingId, data == null ? new byte[0] : data);
            return true;
        } catch (Throwable t) {
            LOGGER.debug("[LuminaModels] runPing({}, {}) failed: {}", uuid, pingId, t.toString());
            return false;
        }
    }

    /** 查询本机当前加载 Avatar 中指定 pingId 对应的 Lua 函数名（用于区分状态型与一次性事件型 Ping）。 */
    public static String getLocalPingName(UUID selfUuid, int pingId) {
        if (!init() || fLuaRuntime == null || fRuntimePing == null || mPingGetName == null || selfUuid == null) {
            return "";
        }
        try {
            Object avatar = mGetLoadedAvatar.invoke(null, selfUuid);
            if (avatar == null) return "";
            Object rt = fLuaRuntime.get(avatar);
            if (rt == null) return "";
            Object pingApi = fRuntimePing.get(rt);
            if (pingApi == null) return "";
            Object name = mPingGetName.invoke(pingApi, pingId);
            return name == null ? "" : name.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** 铁律 5：远端编译或文件替换前仅重置 WatchService 键，绝不盲目触发 loadLocalAvatar。 */
    public static void resetWatchKeys() {
        if (mResetWatchKeys == null) return;
        try {
            mResetWatchKeys.invoke(null);
        } catch (Throwable ignored) {
        }
    }

    /** /lumina debug 输出 Figura 当前所有已加载 Avatar 与权限组/报错信息。 */
    public static void dumpLoadedUsers(Consumer<Component> out) {
        if (!init()) {
            out.accept(Component.literal("Figura 反射初始化失败").withStyle(ChatFormatting.RED));
            return;
        }
        try {
            Object mapObj = fLoadedUsers.get(null);
            if (!(mapObj instanceof Map<?, ?> users)) return;
            for (Map.Entry<?, ?> entry : users.entrySet()) {
                Object userData = entry.getValue();
                java.util.Queue<?> avatars = (java.util.Queue<?>) cUserData.getMethod("getAvatars").invoke(userData);
                Object main = mGetMainAvatar.invoke(userData);
                String name = main == null ? "-" : String.valueOf(fAvatarName.get(main));
                Object nbt = main == null ? null : fAvatarNbt.get(main);
                int tags = nbt instanceof CompoundTag tag ? tag.size() : 0;

                String extra = "";
                if (main != null) {
                    Object complexity = fAvatarComplexity.get(main);
                    int cMax = fInstructionsMax.getInt(complexity);
                    Object err = fAvatarErrorText.get(main);
                    extra = " loaded=" + fAvatarLoaded.getBoolean(main)
                        + " scriptErr=" + fAvatarScriptError.getBoolean(main)
                        + " complexity=" + cMax
                        + (err == null ? "" : " err=" + err);
                }
                String perm = "?";
                try {
                    Object pack = mPermissionGet.invoke(null, entry.getKey());
                    if (pack != null) perm = String.valueOf(pack.getClass().getMethod("getCategory").invoke(pack));
                } catch (Throwable ignored) {
                }
                out.accept(Component.literal("  " + entry.getKey() + " avatars=" + avatars.size()
                    + " main=" + name + " nbt=" + tags + " perms=" + perm + extra));
            }
        } catch (Throwable t) {
            out.accept(Component.literal("dump 失败: " + t).withStyle(ChatFormatting.RED));
        }
    }
}
