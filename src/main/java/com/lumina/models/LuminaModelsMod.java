package com.lumina.models;

import com.lumina.models.config.ModelConfig;
import com.lumina.models.network.ModPayloads;
import com.lumina.models.server.BlobUploadManager;
import com.lumina.models.server.ModelCommands;
import com.lumina.models.server.PingStateManager;
import com.lumina.models.server.SyncManager;
import com.lumina.models.server.UploadManager;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.EntityTrackingEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * LuminaModels v2.0.0 公共/服务端入口。
 */
public class LuminaModelsMod implements ModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("LuminaModels");

    @Override
    public void onInitialize() {
        ModelConfig.load();
        ModPayloads.registerAll();

        ServerPlayNetworking.registerGlobalReceiver(ModPayloads.CheckReportPayload.TYPE, (payload, context) -> {
            ServerPlayer player = context.player();
            context.server().execute(() -> SyncManager.onCheckReport(player, payload));
        });

        ServerPlayNetworking.registerGlobalReceiver(ModPayloads.UploadChunkPayload.TYPE, (payload, context) -> {
            ServerPlayer player = context.player();
            context.server().execute(() -> UploadManager.onChunk(player, payload));
        });

        ServerPlayNetworking.registerGlobalReceiver(ModPayloads.UploadAbortPayload.TYPE, (payload, context) -> {
            ServerPlayer player = context.player();
            context.server().execute(() -> UploadManager.onAbort(player, payload));
        });

        ServerPlayNetworking.registerGlobalReceiver(ModPayloads.ClientAvatarChangedPayload.TYPE, (payload, context) -> {
            ServerPlayer player = context.player();
            context.server().execute(() -> BlobUploadManager.onClientAvatarChanged(player, payload));
        });

        ServerPlayNetworking.registerGlobalReceiver(ModPayloads.BlobChunkPayload.TYPE, (payload, context) -> {
            ServerPlayer player = context.player();
            context.server().execute(() -> BlobUploadManager.onBlobChunk(player, payload));
        });

        ServerPlayNetworking.registerGlobalReceiver(ModPayloads.PingC2SPayload.TYPE, (payload, context) -> {
            ServerPlayer player = context.player();
            context.server().execute(() -> PingStateManager.onPingFromClient(player, payload));
        });

        EntityTrackingEvents.START_TRACKING.register(PingStateManager::onStartTracking);

        ServerPlayNetworking.registerGlobalReceiver(ModPayloads.ApplyReportPayload.TYPE, (payload, context) -> {
            String who = context.player().getGameProfile().getName();
            context.server().execute(() -> {
                if (payload.ok()) {
                    LOGGER.info("[LuminaModels] {} applied '{}' for {} ({})",
                        who, payload.modelId(), payload.playerUuid(), payload.detail());
                } else {
                    LOGGER.warn("[LuminaModels] {} FAILED to apply '{}' for {}: {}",
                        who, payload.modelId(), payload.playerUuid(), payload.detail());
                }
            });
        });

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
            SyncManager.onJoin(handler.getPlayer()));

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) ->
            SyncManager.onDisconnect(server, handler.getPlayer()));

        ServerTickEvents.END_SERVER_TICK.register(SyncManager::tickJoinSync);

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            ModelCommands.register(dispatcher));

        LOGGER.info("[LuminaModels] v2.2.1 Initialized. CDN Base URL = {}", ModelConfig.get().baseUrl);
    }
}
