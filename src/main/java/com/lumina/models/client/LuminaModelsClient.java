package com.lumina.models.client;

import com.lumina.models.network.ModPayloads;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;

/**
 * LuminaModels v2.0.0 客户端入口。
 */
public class LuminaModelsClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        ClientPlayNetworking.registerGlobalReceiver(ModPayloads.CheckRequestPayload.TYPE, (payload, context) -> {
            FabricLoader loader = FabricLoader.getInstance();
            boolean hasFigura = loader.isModLoaded("figura");
            boolean hasSS = loader.isModLoaded("shouldersurfing");
            boolean hasFcap = loader.isModLoaded("forgeconfigapiport");

            String fabricLoaderVer = modVersion(loader, "fabricloader");
            String luminaVer = modVersion(loader, "lumina_models");
            String figuraVer = hasFigura ? modVersion(loader, "figura") : "";

            ClientPlayNetworking.send(new ModPayloads.CheckReportPayload(
                payload.showGuiReport(), hasFigura, hasSS, hasFcap,
                fabricLoaderVer, luminaVer, figuraVer));
        });

        ClientPlayNetworking.registerGlobalReceiver(ModPayloads.ModelSyncPayload.TYPE, (payload, context) ->
            ClientSyncController.onModelSync(context.client(), payload));

        ClientPlayNetworking.registerGlobalReceiver(ModPayloads.RecipeSyncPayload.TYPE, (payload, context) ->
            ClientSyncController.onRecipeSync(context.client(), payload));

        ClientPlayNetworking.registerGlobalReceiver(ModPayloads.PlayerClearPayload.TYPE, (payload, context) ->
            context.client().execute(() ->
                ClientSyncController.onPlayerClear(ClientSyncController.parseUuid(payload.playerUuid()))));

        ClientPlayNetworking.registerGlobalReceiver(ModPayloads.UploadReadyPayload.TYPE, (payload, context) ->
            context.client().execute(() -> ClientUploadManager.startUpload(payload)));

        ClientPlayNetworking.registerGlobalReceiver(ModPayloads.UploadResultPayload.TYPE, (payload, context) ->
            context.client().execute(() -> ClientUploadManager.onUploadResult(payload)));

        ClientPlayNetworking.registerGlobalReceiver(ModPayloads.CatalogScanRequestPayload.TYPE, (payload, context) ->
            context.client().execute(() -> ClientBlobUploader.onCatalogScanRequest(payload)));

        ClientPlayNetworking.registerGlobalReceiver(ModPayloads.BlobUploadPlanPayload.TYPE, (payload, context) ->
            context.client().execute(() -> ClientBlobUploader.onBlobUploadPlan(payload)));

        ClientPlayNetworking.registerGlobalReceiver(ModPayloads.PingS2CPayload.TYPE, (payload, context) ->
            context.client().execute(() ->
                ClientPingBridge.onRemotePing(
                    ClientSyncController.parseUuid(payload.senderUuid()),
                    payload.pingId(),
                    payload.data())));

        ClientPlayNetworking.registerGlobalReceiver(ModPayloads.PingSnapshotPayload.TYPE, (payload, context) ->
            context.client().execute(() ->
                ClientPingBridge.onRemoteSnapshot(
                    ClientSyncController.parseUuid(payload.senderUuid()),
                    payload.states())));

        ClientPlayNetworking.registerGlobalReceiver(ModPayloads.RefreshRequestPayload.TYPE, (payload, context) ->
            context.client().execute(() -> ClientPingBridge.onRefreshRequest(payload.forceSelfRescan())));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            ClientUploadManager.tick();
            ClientBlobUploader.tick();
            ClientPingBridge.tick();
            FiguraSelectionWatcher.tick();
            ClientSyncController.tick();
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            ClientUploadManager.reset();
            ClientBlobUploader.reset();
            ClientPingBridge.reset();
            FiguraSelectionWatcher.reset();
            ClientSyncController.reset();
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
            dispatcher.register(ClientCommandManager.literal("lumina")
                .then(ClientCommandManager.literal("debug").executes(ctx -> {
                    ClientSyncController.dumpDebug(msg -> ctx.getSource().sendFeedback(msg));
                    return 1;
                }))));
    }

    private static String modVersion(FabricLoader loader, String modId) {
        return loader.getModContainer(modId)
            .map(c -> c.getMetadata().getVersion().getFriendlyString())
            .orElse("");
    }
}
