package com.lumina.models.server;

import com.lumina.models.config.ModelConfig;
import com.lumina.models.network.ModPayloads;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;

import java.util.Set;

/**
 * 客户端环境识别与非开发者友好的进服引导。
 * 通过通道集合 + CheckReportPayload 区分原版 / 非Fabric / Fabric缺件 / 版本过旧。
 */
public final class OnboardingGuide {
    private OnboardingGuide() {}

    public enum ClientKind {
        READY,
        INSTALLED_NEEDS_UPDATE,
        LEGACY_LUMINA_CLIENT,
        FABRIC_NO_MOD,
        NON_FABRIC_MODDED,
        VANILLA_OR_NO_FABRIC_API
    }

    public record Diagnosis(
        ClientKind kind,
        boolean hasLuminaClient,
        boolean hasFabricApiChannel,
        boolean hasFigura,
        boolean fabricLoaderOk,
        boolean luminaVersionOk,
        String fabricLoaderVersion,
        String luminaVersion,
        String figuraVersion,
        String serverLuminaVersion
    ) {}

    public static Diagnosis diagnose(ServerPlayer player, ModPayloads.CheckReportPayload report) {
        ModelConfig cfg = ModelConfig.get();
        String serverVer = getServerModVersion();
        boolean hasLumina = ServerPlayNetworking.canSend(player, ModPayloads.ModelSyncPayload.TYPE);
        Set<ResourceLocation> sendable = ServerPlayNetworking.getSendable(player);

        boolean hasFabricApi = false;
        boolean hasForgeLike = false;
        boolean hasLegacyLumina = false;
        for (ResourceLocation id : sendable) {
            String ns = id.getNamespace();
            if ("lumina_models".equals(ns) && "model_sync".equals(id.getPath())) {
                hasLegacyLumina = true;
            }
            if (ns.startsWith("fabric")) {
                hasFabricApi = true;
            } else if ("neoforge".equals(ns) || "forge".equals(ns) || "fml".equals(ns) || ns.startsWith("quilt")) {
                hasForgeLike = true;
            }
        }

        if (!hasLumina) {
            ClientKind kind;
            if (hasLegacyLumina) {
                kind = ClientKind.LEGACY_LUMINA_CLIENT;
            } else if (hasFabricApi) {
                kind = ClientKind.FABRIC_NO_MOD;
            } else if (hasForgeLike) {
                kind = ClientKind.NON_FABRIC_MODDED;
            } else {
                kind = ClientKind.VANILLA_OR_NO_FABRIC_API;
            }
            return new Diagnosis(kind, false, hasFabricApi, false, false, false, "", hasLegacyLumina ? "1.x (旧版)" : "", "", serverVer);
        }

        boolean hasFigura = report != null && report.hasFigura();
        String flVer = report != null ? safe(report.fabricLoaderVersion()) : "";
        String lmVer = report != null ? safe(report.luminaModelsVersion()) : "";
        String figVer = report != null ? safe(report.figuraVersion()) : "";
        boolean loaderOk = flVer.isEmpty() || isVersionAtLeast(flVer, cfg.minFabricLoader);
        boolean luminaOk = lmVer.isEmpty() || isVersionAtLeast(lmVer, serverVer);

        ClientKind kind = (hasFigura && loaderOk && luminaOk)
            ? ClientKind.READY
            : ClientKind.INSTALLED_NEEDS_UPDATE;
        return new Diagnosis(kind, true, true, hasFigura, loaderOk, luminaOk, flVer, lmVer, figVer, serverVer);
    }

    /** 进服自动引导：仅在未就绪时发送简明卡片，不打扰已就绪玩家。 */
    public static void sendAutoOnboarding(ServerPlayer player, ModPayloads.CheckReportPayload report) {
        Diagnosis d = diagnose(player, report);
        if (d.kind() == ClientKind.READY) return;
        sendGuideCard(player, d, true);
    }

    /** /model guide 手动唤出引导卡片。 */
    public static void sendManualGuide(ServerPlayer player, ModPayloads.CheckReportPayload report) {
        Diagnosis d = diagnose(player, report);
        sendGuideCard(player, d, false);
    }

    private static void sendGuideCard(ServerPlayer player, Diagnosis d, boolean autoTriggered) {
        ModelConfig cfg = ModelConfig.get();
        player.sendSystemMessage(Component.literal("========== Lumina 模型环境引导 ==========")
            .withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD));

        switch (d.kind()) {
            case READY -> {
                player.sendSystemMessage(Component.literal("✔ 你的客户端模型环境已全部就绪！输入 /model 即可切换模型。")
                    .withStyle(ChatFormatting.GREEN));
            }
            case VANILLA_OR_NO_FABRIC_API -> {
                player.sendSystemMessage(Component.literal("检测到你当前可能是 ")
                    .withStyle(ChatFormatting.YELLOW)
                    .append(Component.literal("原版客户端").withStyle(ChatFormatting.RED, ChatFormatting.BOLD))
                    .append(Component.literal("（或未安装 Fabric API）。").withStyle(ChatFormatting.YELLOW)));
                player.sendSystemMessage(Component.literal("如需显示与互见自定义模型，请先在启动器安装 ")
                    .withStyle(ChatFormatting.GRAY)
                    .append(Component.literal("Minecraft " + cfg.minecraftVersion + " + Fabric (>= " + cfg.minFabricLoader + ")")
                        .withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD))
                    .append(Component.literal("，再运行下方一键安装器自动补齐所有必要 Mod。").withStyle(ChatFormatting.GRAY)));
            }
            case NON_FABRIC_MODDED -> {
                player.sendSystemMessage(Component.literal("检测到你当前使用的是 ")
                    .withStyle(ChatFormatting.YELLOW)
                    .append(Component.literal("非 Fabric 模组端").withStyle(ChatFormatting.RED, ChatFormatting.BOLD))
                    .append(Component.literal("，本服模型组件仅支持 Fabric " + cfg.minecraftVersion + "。").withStyle(ChatFormatting.YELLOW)));
            }
            case LEGACY_LUMINA_CLIENT -> {
                player.sendSystemMessage(Component.literal("检测到你的 ")
                    .withStyle(ChatFormatting.YELLOW)
                    .append(Component.literal("LuminaModels 客户端组件为旧版本 (v1.x)").withStyle(ChatFormatting.RED, ChatFormatting.BOLD))
                    .append(Component.literal("，服务端已升级至 v" + d.serverLuminaVersion() + "！").withStyle(ChatFormatting.YELLOW)));
                player.sendSystemMessage(Component.literal("点击下方一键安装器即可自动识别游戏目录并将旧版替换为最新 v" + d.serverLuminaVersion() + "（重启游戏生效）：")
                    .withStyle(ChatFormatting.GRAY));
            }
            case FABRIC_NO_MOD -> {
                player.sendSystemMessage(Component.literal("✔ 已检测到 Fabric 客户端，但尚未安装必要模型组件（Figura + LuminaModels）。")
                    .withStyle(ChatFormatting.YELLOW));
                player.sendSystemMessage(Component.literal("点击下方一键安装器即可自动识别当前游戏目录并同步所需 Mod：")
                    .withStyle(ChatFormatting.GRAY));
            }
            case INSTALLED_NEEDS_UPDATE -> {
                player.sendSystemMessage(Component.literal("检测到已安装 LuminaModels，但仍有项目需要补齐或更新：")
                    .withStyle(ChatFormatting.YELLOW));
                if (!d.hasFigura()) {
                    player.sendSystemMessage(Component.literal(" • 缺少必要渲染模组：Figura 0.1.6").withStyle(ChatFormatting.RED));
                }
                if (!d.fabricLoaderOk()) {
                    player.sendSystemMessage(Component.literal(" • Fabric Loader 版本过低：当前 " + d.fabricLoaderVersion()
                        + "，要求 >= " + cfg.minFabricLoader).withStyle(ChatFormatting.RED));
                }
                if (!d.luminaVersionOk()) {
                    player.sendSystemMessage(Component.literal(" • LuminaModels 版本过旧：当前 " + d.luminaVersion()
                        + "，服务端版本 " + d.serverLuminaVersion()).withStyle(ChatFormatting.RED));
                }
            }
        }

        if (d.kind() != ClientKind.READY) {
            MutableComponent installerBtn = Component.literal(" [⬇ 下载一键安装器 (Windows)] ").withStyle(style -> style
                .withColor(ChatFormatting.GREEN).withBold(true).withUnderlined(true)
                .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, cfg.getInstallerUrl()))
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                    Component.literal("打开下载一键安装器（自动识别 1.21.4 Fabric 目录并从服务器同步 Mod）\n" + cfg.getInstallerUrl()))));

            MutableComponent detailBtn = Component.literal(" [🔍 查看手动下载直链] ").withStyle(style -> style
                .withColor(ChatFormatting.AQUA)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/model check"))
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                    Component.literal("列出每个 Mod 的检测状态与单文件直链（也适用于 Linux / macOS）"))));

            player.sendSystemMessage(Component.literal("引导: ").withStyle(ChatFormatting.GRAY)
                .append(installerBtn).append(detailBtn));
        }

        if (autoTriggered && d.kind() != ClientKind.READY) {
            player.sendSystemMessage(Component.literal("（随时可输入 /model guide 重新打开本引导）")
                .withStyle(ChatFormatting.DARK_GRAY));
        }
        player.sendSystemMessage(Component.literal("========================================")
            .withStyle(ChatFormatting.AQUA));
    }

    /** 输出完整的 /model check 检测报告与全部 Mod 下载直链。 */
    public static void sendDetailedCheckReport(ServerPlayer player, ModPayloads.CheckReportPayload report) {
        ModelConfig cfg = ModelConfig.get();
        Diagnosis d = diagnose(player, report);

        player.sendSystemMessage(Component.literal("---------- 必要 Mod 检测结果 ----------")
            .withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD));
        player.sendSystemMessage(Component.literal(" • 客户端环境: ").withStyle(ChatFormatting.WHITE)
            .append(describeKind(d)));
        if (!d.fabricLoaderVersion().isEmpty()) {
            player.sendSystemMessage(Component.literal(" • Fabric Loader: ").withStyle(ChatFormatting.WHITE)
                .append(Component.literal(d.fabricLoaderVersion()
                    + (d.fabricLoaderOk() ? " ✔" : " ✘ (需 >= " + cfg.minFabricLoader + ")"))
                    .withStyle(d.fabricLoaderOk() ? ChatFormatting.GREEN : ChatFormatting.RED)));
        }
        player.sendSystemMessage(statusLine("Figura 0.1.6 (必要)", d.hasFigura(), d.figuraVersion()));
        player.sendSystemMessage(statusLine("LuminaModels 客户端组件 (必要)", d.hasLuminaClient(), d.luminaVersion()));
        boolean hasThirdPerson = report != null && report.hasShoulderSurfing() && report.hasForgeConfigApiPort();
        player.sendSystemMessage(statusLine("魔改第三人称 ShoulderSurfing (可选)", hasThirdPerson, ""));

        if (d.kind() != ClientKind.READY) {
            MutableComponent installerBtn = Component.literal(" [⬇ 下载一键安装器 (Windows)] ").withStyle(style -> style
                .withColor(ChatFormatting.GREEN).withBold(true).withUnderlined(true)
                .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, cfg.getInstallerUrl()))
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal(cfg.getInstallerUrl()))));
            player.sendSystemMessage(Component.literal("推荐方式: ").withStyle(ChatFormatting.YELLOW).append(installerBtn));
            player.sendSystemMessage(Component.literal("或手动下载以下必要 Mod 放入 mods 文件夹并重启:").withStyle(ChatFormatting.GRAY));
            for (ModelConfig.ModDownloadEntry m : cfg.requiredMods) {
                player.sendSystemMessage(downloadLinkLine("【必要】" + m.name, cfg.getModUrl(m), ChatFormatting.GREEN));
            }
        } else {
            player.sendSystemMessage(Component.literal("✔ 所有必要 Mod 已就绪！可直接在 /model 中一键切换并互见模型。")
                .withStyle(ChatFormatting.GREEN));
        }

        if (!cfg.optionalMods.isEmpty()) {
            player.sendSystemMessage(Component.literal("可选增强下载 (魔改版第三人称视角):").withStyle(ChatFormatting.LIGHT_PURPLE));
            for (ModelConfig.ModDownloadEntry m : cfg.optionalMods) {
                player.sendSystemMessage(downloadLinkLine("【可选】" + m.name, cfg.getModUrl(m), ChatFormatting.AQUA));
            }
        }
        player.sendSystemMessage(Component.literal("----------------------------------------").withStyle(ChatFormatting.AQUA));
    }

    private static Component describeKind(Diagnosis d) {
        return switch (d.kind()) {
            case READY -> Component.literal("Fabric 1.21.4 (全部就绪)").withStyle(ChatFormatting.GREEN);
            case INSTALLED_NEEDS_UPDATE -> Component.literal("Fabric 1.21.4 (部分组件缺失或版本需更新)").withStyle(ChatFormatting.YELLOW);
            case LEGACY_LUMINA_CLIENT -> Component.literal("Fabric 1.21.4 (LuminaModels 旧版 v1.x，需升级至 v" + d.serverLuminaVersion() + ")").withStyle(ChatFormatting.RED);
            case FABRIC_NO_MOD -> Component.literal("Fabric (未安装 LuminaModels)").withStyle(ChatFormatting.YELLOW);
            case NON_FABRIC_MODDED -> Component.literal("非 Fabric 模组端").withStyle(ChatFormatting.RED);
            case VANILLA_OR_NO_FABRIC_API -> Component.literal("原版客户端 / 未检测到 Fabric API").withStyle(ChatFormatting.RED);
        };
    }

    private static Component statusLine(String label, boolean ok, String version) {
        String suffix = (version != null && !version.isEmpty()) ? " (" + version + ")" : "";
        return Component.literal(" • " + label + ": ").withStyle(ChatFormatting.WHITE)
            .append(Component.literal((ok ? "✔ 已安装" : "✘ 未检测到") + suffix)
                .withStyle(ok ? ChatFormatting.GREEN : ChatFormatting.RED));
    }

    private static Component downloadLinkLine(String label, String url, ChatFormatting color) {
        return Component.literal("   ⬇ " + label + " ").withStyle(color)
            .append(Component.literal("[点击下载]").withStyle(style -> style
                .withColor(ChatFormatting.YELLOW).withUnderlined(true)
                .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url))
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal(url)))));
    }

    public static String getServerModVersion() {
        return FabricLoader.getInstance()
            .getModContainer("lumina_models")
            .map(c -> c.getMetadata().getVersion().getFriendlyString())
            .orElse("2.0.0");
    }

    /** 宽松 SemVer 比较：支持 "0.16.14"、"0.16.14+1.21.4"、"2.0.0-beta.1" 等格式。 */
    public static boolean isVersionAtLeast(String actual, String minRequired) {
        if (actual == null || actual.isBlank() || minRequired == null || minRequired.isBlank()) return true;
        int[] a = parseNumericParts(actual);
        int[] b = parseNumericParts(minRequired);
        int len = Math.max(a.length, b.length);
        for (int i = 0; i < len; i++) {
            int av = i < a.length ? a[i] : 0;
            int bv = i < b.length ? b[i] : 0;
            if (av != bv) return av > bv;
        }
        return true;
    }

    private static int[] parseNumericParts(String ver) {
        String core = ver.split("[+-]", 2)[0];
        String[] parts = core.split("\\.");
        int[] nums = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String digits = parts[i].replaceAll("[^0-9]", "");
            try {
                nums[i] = digits.isEmpty() ? 0 : Integer.parseInt(digits);
            } catch (NumberFormatException e) {
                nums[i] = 0;
            }
        }
        return nums;
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }
}
