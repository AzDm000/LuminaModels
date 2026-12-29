package com.lumina.models.server;

import com.lumina.models.config.ConsentStore;
import com.lumina.models.config.ModelConfig;
import com.lumina.models.network.ModPayloads;
import com.lumina.models.permission.LuckPermsBridge;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * /model 树形指令面板、增量上传与超限玩家放行/收回 (/model consent) 管理。
 */
public final class ModelCommands {
    private static final int PAGE_SIZE = 15;

    private ModelCommands() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("model")
            .executes(ctx -> {
                ServerPlayer player = ctx.getSource().getPlayerOrException();
                sendTreePanel(player, 1);
                return 1;
            })
            .then(Commands.literal("page")
                .then(Commands.argument("page", IntegerArgumentType.integer(1)).executes(ctx -> {
                    ServerPlayer player = ctx.getSource().getPlayerOrException();
                    sendTreePanel(player, IntegerArgumentType.getInteger(ctx, "page"));
                    return 1;
                })))
            .then(Commands.literal("family")
                .then(Commands.argument("familyId", StringArgumentType.word())
                    .executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        sendFamilyPanel(player, StringArgumentType.getString(ctx, "familyId"), 1);
                        return 1;
                    })
                    .then(Commands.argument("page", IntegerArgumentType.integer(1)).executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        sendFamilyPanel(player,
                            StringArgumentType.getString(ctx, "familyId"),
                            IntegerArgumentType.getInteger(ctx, "page"));
                        return 1;
                    }))))
            .then(Commands.literal("check").executes(ctx -> {
                ServerPlayer player = ctx.getSource().getPlayerOrException();
                triggerModCheck(player);
                return 1;
            }))
            .then(Commands.literal("guide").executes(ctx -> {
                ServerPlayer player = ctx.getSource().getPlayerOrException();
                OnboardingGuide.sendManualGuide(player, SyncManager.getClientReport(player.getUUID()));
                return 1;
            }))
            .then(Commands.literal("refresh").executes(ctx -> {
                ServerPlayer player = ctx.getSource().getPlayerOrException();
                MinecraftServer server = ctx.getSource().getServer();
                int peers = SyncManager.refreshForPlayer(server, player);
                player.sendSystemMessage(Component.literal(
                    "[LuminaModels] 已触发全量兜底刷新：已同步 " + peers + " 名在线玩家模型与状态，并正在刷新你本机的服务端状态。")
                    .withStyle(ChatFormatting.GREEN));
                return 1;
            }))
            .then(Commands.literal("consent")
                .executes(ctx -> {
                    ServerPlayer player = ctx.getSource().getPlayerOrException();
                    sendConsentPanel(player, 1);
                    return 1;
                })
                .then(Commands.argument("page", IntegerArgumentType.integer(1)).executes(ctx -> {
                    ServerPlayer player = ctx.getSource().getPlayerOrException();
                    sendConsentPanel(player, IntegerArgumentType.getInteger(ctx, "page"));
                    return 1;
                }))
                .then(Commands.literal("allow")
                    .then(Commands.argument("target", StringArgumentType.word()).executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        handleConsentChange(player, StringArgumentType.getString(ctx, "target"), true);
                        return 1;
                    })))
                .then(Commands.literal("revoke")
                    .then(Commands.argument("target", StringArgumentType.word()).executes(ctx -> {
                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                        handleConsentChange(player, StringArgumentType.getString(ctx, "target"), false);
                        return 1;
                    }))))
            .then(Commands.literal("select")
                .then(Commands.argument("ref", StringArgumentType.greedyString()).executes(ctx -> {
                    ServerPlayer player = ctx.getSource().getPlayerOrException();
                    handleSelect(player, StringArgumentType.getString(ctx, "ref").trim());
                    return 1;
                })))
            .then(Commands.literal("upload")
                .executes(ctx -> {
                    ServerPlayer player = ctx.getSource().getPlayerOrException();
                    if (!checkAdminPerm(player)) return 0;
                    BlobUploadManager.beginCatalogUpload(player, "", "");
                    return 1;
                })
                .then(Commands.argument("args", StringArgumentType.greedyString()).executes(ctx -> {
                    ServerPlayer player = ctx.getSource().getPlayerOrException();
                    if (!checkAdminPerm(player)) return 0;
                    String raw = StringArgumentType.getString(ctx, "args").trim();
                    int sp = raw.indexOf(' ');
                    String targetRef = sp > 0 ? raw.substring(0, sp).trim() : raw;
                    String displayName = sp > 0 ? raw.substring(sp + 1).trim() : "";
                    BlobUploadManager.beginCatalogUpload(player, targetRef, displayName);
                    return 1;
                })))
            .then(Commands.literal("reload")
                .requires(ModelCommands::hasAdminSource)
                .executes(ctx -> {
                    ModelConfig.load();
                    ctx.getSource().sendSuccess(() -> Component.literal(
                        "[LuminaModels] 配置已热重载 (模型族: " + ModelConfig.get().families.size()
                            + ", 0级已用: " + BlobUploadManager.formatMb(BlobStore.totalStoredBytes()) + ")")
                        .withStyle(ChatFormatting.GREEN), false);
                    return 1;
                }))
            .then(Commands.literal("resync")
                .requires(ModelCommands::hasAdminSource)
                .executes(ctx -> {
                    MinecraftServer server = ctx.getSource().getServer();
                    int total = SyncManager.resyncAllOnline(server);
                    ctx.getSource().sendSuccess(() -> Component.literal(
                        "[LuminaModels] 已重新广播 " + total + " 条在线玩家模型选择给 "
                            + server.getPlayerList().getPlayerCount() + " 名在线玩家")
                        .withStyle(ChatFormatting.GREEN), false);
                    return total;
                }))
            .then(Commands.literal("status")
                .requires(ModelCommands::hasAdminSource)
                .executes(ctx -> {
                    MinecraftServer server = ctx.getSource().getServer();
                    ModelConfig cfg = ModelConfig.get();
                    ctx.getSource().sendSuccess(() -> Component.literal("---------- LuminaModels v2.1 服务端状态 ----------")
                        .withStyle(ChatFormatting.AQUA), false);
                    ctx.getSource().sendSuccess(() -> Component.literal(
                        " 0级存储池: " + BlobUploadManager.formatMb(BlobStore.totalStoredBytes())
                            + " / " + BlobUploadManager.formatMb(cfg.tier0GlobalMaxBytes)
                            + " | 2级=" + BlobUploadManager.formatMb(cfg.tier2AutoSyncMaxBytes)
                            + " | 1级=" + BlobUploadManager.formatMb(cfg.tier1MaxBytes))
                        .withStyle(ChatFormatting.YELLOW), false);
                    for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                        boolean clientMod = ServerPlayNetworking.canSend(p, ModPayloads.ModelSyncPayload.TYPE);
                        ModPayloads.CheckReportPayload rep = SyncManager.getClientReport(p.getUUID());
                        String catalogSel = ModelConfig.SELECTIONS.get(p.getUUID());
                        AutoSyncRegistry.ActiveAutoModel auto = AutoSyncRegistry.get(p.getUUID());
                        String modelDesc;
                        if (catalogSel != null) {
                            modelDesc = "[可信库] " + catalogSel;
                        } else if (auto != null) {
                            modelDesc = "[自动同步] " + auto.displayName() + " ("
                                + BlobUploadManager.formatMb(auto.compressedSize())
                                + (auto.isOverTier2() ? ", 需放行" : ", 全自动") + ")";
                        } else {
                            modelDesc = "none";
                        }
                        String extra = clientMod
                            ? (rep != null
                                ? " (v" + rep.luminaModelsVersion() + ", Fabric " + rep.fabricLoaderVersion() + ")"
                                : " (客户端: 已安装)")
                            : " (客户端: 未安装)";
                        String line = " • " + p.getGameProfile().getName() + " -> " + modelDesc + extra;
                        ctx.getSource().sendSuccess(() -> Component.literal(line).withStyle(ChatFormatting.GRAY), false);
                    }
                    ctx.getSource().sendSuccess(() -> Component.literal("--------------------------------------------------")
                        .withStyle(ChatFormatting.AQUA), false);
                    return 1;
                }))
        );
    }

    private static boolean hasAdminSource(CommandSourceStack src) {
        if (src.hasPermission(2)) return true;
        ServerPlayer player = src.getPlayer();
        return player != null && LuckPermsBridge.hasAdminAccess(player);
    }

    private static boolean checkAdminPerm(ServerPlayer player) {
        if (LuckPermsBridge.hasAdminAccess(player)) return true;
        player.sendSystemMessage(Component.literal("[LuminaModels] 该操作需要管理权限 ("
            + ModelConfig.get().adminPermissionNode + " 或 OP)。").withStyle(ChatFormatting.RED));
        return false;
    }

    /** 一级树形面板：展示模型族（Family），支持每页最多 15 条分页。 */
    private static void sendTreePanel(ServerPlayer player, int requestedPage) {
        ModelConfig cfg = ModelConfig.get();
        String curCatalog = ModelConfig.SELECTIONS.get(player.getUUID());
        AutoSyncRegistry.ActiveAutoModel curAuto = AutoSyncRegistry.get(player.getUUID());
        String curDesc = curCatalog != null ? curCatalog
            : (curAuto != null ? "[自动同步] " + curAuto.displayName() : "none");

        player.sendSystemMessage(Component.literal("========== Lumina 树形模型管理面板 ==========")
            .withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD));
        player.sendSystemMessage(Component.literal("当前模型: ").withStyle(ChatFormatting.GRAY)
            .append(Component.literal(curDesc).withStyle(ChatFormatting.YELLOW)));

        MutableComponent checkBtn = Component.literal(" [🔍 检测 Mod] ").withStyle(style -> style
            .withColor(ChatFormatting.GREEN).withBold(true)
            .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/model check")));
        MutableComponent guideBtn = Component.literal(" [📘 安装引导] ").withStyle(style -> style
            .withColor(ChatFormatting.AQUA)
            .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/model guide")));
        MutableComponent consentBtn = Component.literal(" [🛡 超限放行名单] ").withStyle(style -> style
            .withColor(ChatFormatting.GOLD)
            .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/model consent"))
            .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                Component.literal("管理超出 2 级上限玩家的自动加载放行/收回权限"))));
        MutableComponent refreshBtn = Component.literal(" [🔄 刷新同步] ").withStyle(style -> style
            .withColor(ChatFormatting.YELLOW)
            .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/model refresh"))
            .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                Component.literal("兜底刷新：重新同步其他玩家模型与状态，并刷新自身服务端状态"))));

        player.sendSystemMessage(Component.literal("工具: ").withStyle(ChatFormatting.GRAY)
            .append(checkBtn).append(guideBtn).append(consentBtn).append(refreshBtn));

        player.sendSystemMessage(Component.literal("可信模型库 (按角色分组，不参与超限屏蔽):").withStyle(ChatFormatting.GOLD));
        int total = cfg.families.size();
        int totalPages = Math.max(1, (total + PAGE_SIZE - 1) / PAGE_SIZE);
        int page = Math.max(1, Math.min(requestedPage, totalPages));
        int from = (page - 1) * PAGE_SIZE;
        int to = Math.min(total, from + PAGE_SIZE);

        for (int i = from; i < to; i++) {
            ModelConfig.FamilyEntry fam = cfg.families.get(i);
            int count = fam.variants.size();
            String defaultRef = fam.id + "/" + (fam.defaultVariantId != null ? fam.defaultVariantId
                : (count > 0 ? fam.variants.get(0).id : ""));

            MutableComponent expandBtn = Component.literal(" [展开 " + count + " 个版本] ").withStyle(style -> style
                .withColor(ChatFormatting.AQUA)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/model family " + fam.id))
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                    Component.literal("查看 " + fam.name + " 下的所有迭代版本"))));

            MutableComponent quickBtn = Component.literal(" [切换默认] ").withStyle(style -> style
                .withColor(ChatFormatting.GREEN)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/model select " + defaultRef)));

            player.sendSystemMessage(Component.literal(" ▸ " + fam.name)
                .withStyle(style -> style.withColor(ChatFormatting.WHITE)
                    .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                        Component.literal("模型族 ID: " + fam.id))))
                .append(expandBtn).append(quickBtn));
        }

        if (totalPages > 1) {
            sendPaginationBar(player, page, totalPages, "/model page ");
        }
        player.sendSystemMessage(Component.literal("已显示共 " + total + " 个模型族").withStyle(ChatFormatting.GRAY));

        MutableComponent clearBtn = Component.literal(" [恢复原版外观] ").withStyle(style -> style
            .withColor(ChatFormatting.GRAY)
            .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/model select none")));
        player.sendSystemMessage(clearBtn);

        if (LuckPermsBridge.hasAdminAccess(player)) {
            MutableComponent uploadBtn = Component.literal(" [⬆ 增量上传当前模型至树形库] ").withStyle(style -> style
                .withColor(ChatFormatting.LIGHT_PURPLE).withBold(true)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/model upload"))
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                    Component.literal("自动去重上传当前 Figura 加载的模型，按同源资源自动归入对应角色树\n也可用 /model upload <角色>/<版本> [显示名]"))));
            player.sendSystemMessage(Component.literal("管理: ").withStyle(ChatFormatting.GRAY).append(uploadBtn));
        }
        player.sendSystemMessage(Component.literal("=============================================")
            .withStyle(ChatFormatting.AQUA));
    }

    /** 二级树形面板：展开指定模型族下的全部版本（每页最多 15 条）。 */
    private static void sendFamilyPanel(ServerPlayer player, String familyId, int requestedPage) {
        ModelConfig.FamilyEntry fam = ModelConfig.get().findFamily(familyId);
        if (fam == null) {
            player.sendSystemMessage(Component.literal("[LuminaModels] 未找到模型族: " + familyId)
                .withStyle(ChatFormatting.RED));
            return;
        }
        int total = fam.variants.size();
        int totalPages = Math.max(1, (total + PAGE_SIZE - 1) / PAGE_SIZE);
        int page = Math.max(1, Math.min(requestedPage, totalPages));
        int from = (page - 1) * PAGE_SIZE;
        int to = Math.min(total, from + PAGE_SIZE);

        player.sendSystemMessage(Component.literal("===== 模型族: " + fam.name + " =====")
            .withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD));
        for (int i = from; i < to; i++) {
            ModelConfig.VariantEntry v = fam.variants.get(i);
            String fullRef = fam.id + "/" + v.id;
            MutableComponent useBtn = Component.literal(" [切换] ").withStyle(style -> style
                .withColor(ChatFormatting.GREEN)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/model select " + fullRef)));
            String tag = v.isBlobBased()
                ? " (" + v.files.size() + " 文件, " + BlobUploadManager.formatMb(v.compressedSize) + ")"
                : " (旧整包)";
            player.sendSystemMessage(Component.literal("  ├─ " + v.name)
                .withStyle(style -> style.withColor(ChatFormatting.WHITE)
                    .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                        Component.literal("版本 ID: " + fullRef))))
                .append(Component.literal(tag).withStyle(ChatFormatting.DARK_GRAY))
                .append(useBtn));
        }
        player.sendSystemMessage(Component.literal("已显示共 " + total + " 个版本").withStyle(ChatFormatting.GRAY));
        if (totalPages > 1) {
            sendPaginationBar(player, page, totalPages, "/model family " + fam.id + " ");
        }
        MutableComponent backBtn = Component.literal(" [< 返回一级模型树] ").withStyle(style -> style
            .withColor(ChatFormatting.YELLOW)
            .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/model")));
        player.sendSystemMessage(backBtn);
    }

    /** /model consent：展示超出 2 级上限但未超 1 级上限的玩家名单（每页最多 15 条）。 */
    private static void sendConsentPanel(ServerPlayer viewer, int requestedPage) {
        MinecraftServer server = viewer.getServer();
        if (server == null) return;
        ModelConfig cfg = ModelConfig.get();

        List<AutoSyncRegistry.ActiveAutoModel> overTier2 = AutoSyncRegistry.listOverTier2Models();
        Set<UUID> shownSet = new LinkedHashSet<>();
        for (AutoSyncRegistry.ActiveAutoModel m : overTier2) {
            if (!m.ownerUuid().equals(viewer.getUUID())) shownSet.add(m.ownerUuid());
        }
        for (UUID allowed : ConsentStore.getAllowedTargets(viewer.getUUID())) {
            if (server.getPlayerList().getPlayer(allowed) != null) {
                shownSet.add(allowed);
            }
        }
        List<UUID> shown = new java.util.ArrayList<>(shownSet);

        viewer.sendSystemMessage(Component.literal("====== 超限自动同步放行名单 (/model consent) ======")
            .withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD));
        viewer.sendSystemMessage(Component.literal("规则: 自动同步模型 > "
            + BlobUploadManager.formatMb(cfg.tier2AutoSyncMaxBytes) + " 且 <= "
            + BlobUploadManager.formatMb(cfg.tier1MaxBytes)
            + " 时默认屏蔽；点击下方按钮可随时放行或收回。")
            .withStyle(ChatFormatting.GRAY));

        if (shown.isEmpty()) {
            viewer.sendSystemMessage(Component.literal("当前没有超出 2 级上限的在线玩家。")
                .withStyle(ChatFormatting.GREEN));
        } else {
            int total = shown.size();
            int totalPages = Math.max(1, (total + PAGE_SIZE - 1) / PAGE_SIZE);
            int page = Math.max(1, Math.min(requestedPage, totalPages));
            int from = (page - 1) * PAGE_SIZE;
            int to = Math.min(total, from + PAGE_SIZE);

            for (int i = from; i < to; i++) {
                UUID targetUuid = shown.get(i);
                ServerPlayer target = server.getPlayerList().getPlayer(targetUuid);
                if (target == null) continue;
                AutoSyncRegistry.ActiveAutoModel auto = AutoSyncRegistry.get(targetUuid);
                boolean allowed = ConsentStore.isAllowed(viewer.getUUID(), targetUuid);
                String sizeInfo = auto != null
                    ? ("「" + auto.displayName() + "」" + BlobUploadManager.formatMb(auto.compressedSize()))
                    : "（当前使用合规/可信模型）";

                MutableComponent allowBtn = Component.literal(" [✔ 放行] ").withStyle(style -> style
                    .withColor(ChatFormatting.GREEN).withBold(!allowed)
                    .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/model consent allow " + targetUuid)));
                MutableComponent revokeBtn = Component.literal(" [✘ 收回/拒绝] ").withStyle(style -> style
                    .withColor(ChatFormatting.RED).withBold(allowed)
                    .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/model consent revoke " + targetUuid)));

                viewer.sendSystemMessage(Component.literal(" • " + target.getGameProfile().getName() + " ")
                    .withStyle(ChatFormatting.WHITE)
                    .append(Component.literal(sizeInfo + " ").withStyle(ChatFormatting.GRAY))
                    .append(Component.literal(allowed ? "[已放行]" : "[已屏蔽]")
                        .withStyle(allowed ? ChatFormatting.GREEN : ChatFormatting.YELLOW))
                    .append(allowBtn)
                    .append(revokeBtn));
            }
            viewer.sendSystemMessage(Component.literal("已显示共 " + total + " 名玩家").withStyle(ChatFormatting.GRAY));
            if (totalPages > 1) {
                sendPaginationBar(viewer, page, totalPages, "/model consent ");
            }
        }
        viewer.sendSystemMessage(Component.literal("===================================================")
            .withStyle(ChatFormatting.GOLD));
    }

    private static void sendPaginationBar(ServerPlayer player, int page, int totalPages, String cmdPrefix) {
        MutableComponent bar = Component.literal("页码: ").withStyle(ChatFormatting.GRAY);
        if (page > 1) {
            bar.append(Component.literal("[< 上一页] ").withStyle(style -> style
                .withColor(ChatFormatting.AQUA)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, cmdPrefix + (page - 1)))));
        } else {
            bar.append(Component.literal("[< 上一页] ").withStyle(ChatFormatting.DARK_GRAY));
        }
        bar.append(Component.literal(page + " / " + totalPages + " ").withStyle(ChatFormatting.YELLOW));
        if (page < totalPages) {
            bar.append(Component.literal("[下一页 >]").withStyle(style -> style
                .withColor(ChatFormatting.AQUA)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, cmdPrefix + (page + 1)))));
        } else {
            bar.append(Component.literal("[下一页 >]").withStyle(ChatFormatting.DARK_GRAY));
        }
        player.sendSystemMessage(bar);
    }

    private static void handleConsentChange(ServerPlayer viewer, String targetToken, boolean allow) {
        MinecraftServer server = viewer.getServer();
        if (server == null) return;

        ServerPlayer target = null;
        try {
            target = server.getPlayerList().getPlayer(UUID.fromString(targetToken));
        } catch (IllegalArgumentException ignored) {
            target = server.getPlayerList().getPlayerByName(targetToken);
        }
        if (target == null) {
            viewer.sendSystemMessage(Component.literal("[LuminaModels] 未找到在线玩家: " + targetToken)
                .withStyle(ChatFormatting.RED));
            return;
        }
        if (target.getUUID().equals(viewer.getUUID())) return;

        if (allow) {
            ConsentStore.allow(viewer.getUUID(), target.getUUID());
            viewer.sendSystemMessage(Component.literal("[LuminaModels] 已放行 " + target.getGameProfile().getName()
                + " 的超限模型自动加载。").withStyle(ChatFormatting.GREEN));
        } else {
            ConsentStore.revoke(viewer.getUUID(), target.getUUID());
            viewer.sendSystemMessage(Component.literal("[LuminaModels] 已收回 " + target.getGameProfile().getName()
                + " 的超限模型自动加载权限。").withStyle(ChatFormatting.YELLOW));
        }
        // 立即刷新该目标在 viewer 客户端上的显示状态（放行则立即拉取+补发状态快照，收回则立即卸载）
        SyncManager.syncTargetToViewer(target, viewer, true);
        if (allow) {
            PingStateManager.sendSnapshotToViewer(target, viewer);
        }
        sendConsentPanel(viewer, 1);
    }

    private static void triggerModCheck(ServerPlayer player) {
        if (ServerPlayNetworking.canSend(player, ModPayloads.CheckRequestPayload.TYPE)) {
            ServerPlayNetworking.send(player, new ModPayloads.CheckRequestPayload(true));
        } else {
            OnboardingGuide.sendDetailedCheckReport(player, null);
        }
    }

    private static void handleSelect(ServerPlayer player, String ref) {
        MinecraftServer server = player.getServer();
        if (server == null) return;

        if ("none".equalsIgnoreCase(ref)) {
            ModelConfig.SELECTIONS.remove(player.getUUID());
            ModelConfig.saveSelections();
            AutoSyncRegistry.remove(player.getUUID());
            PingStateManager.clearState(player.getUUID());
            SyncManager.broadcastClearModel(server, player.getUUID());
            player.sendSystemMessage(Component.literal("[LuminaModels] 已恢复原版外观并同步给在线玩家。")
                .withStyle(ChatFormatting.YELLOW));
            return;
        }

        ModelConfig.ResolvedVariant rv = ModelConfig.get().findVariant(ref);
        if (rv != null) {
            String fullKey = rv.fullKey();
            ModelConfig.SELECTIONS.put(player.getUUID(), fullKey);
            ModelConfig.saveSelections();
            AutoSyncRegistry.remove(player.getUUID());
            PingStateManager.clearState(player.getUUID());
            SyncManager.syncPlayerToAll(server, player);
            player.sendSystemMessage(Component.literal("[LuminaModels] 已切换为可信库模型 " + rv.family().name
                + " / " + rv.variant().name + "，正在同步给同服玩家...").withStyle(ChatFormatting.GREEN));
            return;
        }

        ModelConfig.ModelEntry legacy = ModelConfig.get().findModel(ref);
        if (legacy != null) {
            ModelConfig.SELECTIONS.put(player.getUUID(), legacy.id);
            ModelConfig.saveSelections();
            AutoSyncRegistry.remove(player.getUUID());
            PingStateManager.clearState(player.getUUID());
            SyncManager.syncPlayerToAll(server, player);
            player.sendSystemMessage(Component.literal("[LuminaModels] 已切换为 " + legacy.name
                + "，正在同步给同服玩家...").withStyle(ChatFormatting.GREEN));
            return;
        }

        player.sendSystemMessage(Component.literal("[LuminaModels] 未找到模型: " + ref)
            .withStyle(ChatFormatting.RED));
    }
}
