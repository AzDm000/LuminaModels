package com.lumina.models.network;

import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 双端自定义网络数据包定义（v2.1.0 协议）。
 */
public final class ModPayloads {
    private ModPayloads() {}

    /** S2C: 请求客户端上报环境与 Mod 版本信息（v2 协议隔离） */
    public record CheckRequestPayload(boolean showGuiReport) implements CustomPacketPayload {
        public static final Type<CheckRequestPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("lumina_models", "check_req_v2"));
        public static final StreamCodec<RegistryFriendlyByteBuf, CheckRequestPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.BOOL, CheckRequestPayload::showGuiReport,
            CheckRequestPayload::new
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S: 客户端上报已装 Mod 状态与精确版本号（含 fabricloader / lumina_models / figura） */
    public record CheckReportPayload(
        boolean showGuiReport,
        boolean hasFigura,
        boolean hasShoulderSurfing,
        boolean hasForgeConfigApiPort,
        String fabricLoaderVersion,
        String luminaModelsVersion,
        String figuraVersion
    ) implements CustomPacketPayload {
        public static final Type<CheckReportPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("lumina_models", "check_rep_v2"));

        public static final StreamCodec<RegistryFriendlyByteBuf, CheckReportPayload> CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeBoolean(p.showGuiReport);
                buf.writeBoolean(p.hasFigura);
                buf.writeBoolean(p.hasShoulderSurfing);
                buf.writeBoolean(p.hasForgeConfigApiPort);
                buf.writeUtf(p.fabricLoaderVersion == null ? "" : p.fabricLoaderVersion, 64);
                buf.writeUtf(p.luminaModelsVersion == null ? "" : p.luminaModelsVersion, 64);
                buf.writeUtf(p.figuraVersion == null ? "" : p.figuraVersion, 64);
            },
            buf -> new CheckReportPayload(
                buf.readBoolean(),
                buf.readBoolean(),
                buf.readBoolean(),
                buf.readBoolean(),
                buf.readUtf(64),
                buf.readUtf(64),
                buf.readUtf(64)
            )
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** S2C: 模型同步包，随包携带精确 sha256 避免 HTTP HEAD 猜测（v2 协议隔离，防止向 v1 客户端误发包） */
    public record ModelSyncPayload(String playerUuid, String modelId, String downloadUrl, String sha256)
        implements CustomPacketPayload {
        public static final Type<ModelSyncPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("lumina_models", "model_sync_v2"));
        public static final StreamCodec<RegistryFriendlyByteBuf, ModelSyncPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.STRING_UTF8, ModelSyncPayload::playerUuid,
            ByteBufCodecs.STRING_UTF8, ModelSyncPayload::modelId,
            ByteBufCodecs.STRING_UTF8, ModelSyncPayload::downloadUrl,
            ByteBufCodecs.STRING_UTF8, ModelSyncPayload::sha256,
            ModelSyncPayload::new
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** S2C: 玩家断线通知，释放客户端不再需要的远端玩家状态 */
    public record PlayerClearPayload(String playerUuid) implements CustomPacketPayload {
        public static final Type<PlayerClearPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("lumina_models", "player_clear"));
        public static final StreamCodec<RegistryFriendlyByteBuf, PlayerClearPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.STRING_UTF8, PlayerClearPayload::playerUuid,
            PlayerClearPayload::new
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S: 客户端回执（应用本机或远端模型成功/失败） */
    public record ApplyReportPayload(String playerUuid, String modelId, boolean ok, String detail)
        implements CustomPacketPayload {
        public static final Type<ApplyReportPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("lumina_models", "apply_report"));
        public static final StreamCodec<RegistryFriendlyByteBuf, ApplyReportPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.STRING_UTF8, ApplyReportPayload::playerUuid,
            ByteBufCodecs.STRING_UTF8, ApplyReportPayload::modelId,
            ByteBufCodecs.BOOL, ApplyReportPayload::ok,
            ByteBufCodecs.STRING_UTF8, ApplyReportPayload::detail,
            ApplyReportPayload::new
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** S2C: 通知客户端打包并上传指定模型 */
    public record UploadReadyPayload(String modelId, String displayName, int chunkSize, int maxBytes)
        implements CustomPacketPayload {
        public static final Type<UploadReadyPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("lumina_models", "upload_ready"));
        public static final StreamCodec<RegistryFriendlyByteBuf, UploadReadyPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.STRING_UTF8, UploadReadyPayload::modelId,
            ByteBufCodecs.STRING_UTF8, UploadReadyPayload::displayName,
            ByteBufCodecs.VAR_INT, UploadReadyPayload::chunkSize,
            ByteBufCodecs.VAR_INT, UploadReadyPayload::maxBytes,
            UploadReadyPayload::new
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S: 上传分片 */
    public record UploadChunkPayload(String modelId, int index, int total, byte[] data)
        implements CustomPacketPayload {
        public static final Type<UploadChunkPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("lumina_models", "upload_chunk"));
        public static final StreamCodec<RegistryFriendlyByteBuf, UploadChunkPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.STRING_UTF8, UploadChunkPayload::modelId,
            ByteBufCodecs.VAR_INT, UploadChunkPayload::index,
            ByteBufCodecs.VAR_INT, UploadChunkPayload::total,
            ByteBufCodecs.byteArray(64 * 1024), UploadChunkPayload::data,
            UploadChunkPayload::new
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S: 中止上传 */
    public record UploadAbortPayload(String modelId, String reason) implements CustomPacketPayload {
        public static final Type<UploadAbortPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("lumina_models", "upload_abort"));
        public static final StreamCodec<RegistryFriendlyByteBuf, UploadAbortPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.STRING_UTF8, UploadAbortPayload::modelId,
            ByteBufCodecs.STRING_UTF8, UploadAbortPayload::reason,
            UploadAbortPayload::new
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** S2C: 上传结果 */
    public record UploadResultPayload(boolean ok, String message) implements CustomPacketPayload {
        public static final Type<UploadResultPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("lumina_models", "upload_result"));
        public static final StreamCodec<RegistryFriendlyByteBuf, UploadResultPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.BOOL, UploadResultPayload::ok,
            ByteBufCodecs.STRING_UTF8, UploadResultPayload::message,
            UploadResultPayload::new
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** S2C: 基于文件级 Blob 池的模型配方同步包（按需仅下载缺失文件） */
    public record RecipeSyncPayload(
        String playerUuid,
        String modelKey,
        String recipeHash,
        String blobBaseUrl,
        Map<String, String> files
    ) implements CustomPacketPayload {
        public static final Type<RecipeSyncPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("lumina_models", "recipe_sync_v2"));
        public static final StreamCodec<RegistryFriendlyByteBuf, RecipeSyncPayload> CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeUtf(p.playerUuid, 64);
                buf.writeUtf(p.modelKey, 128);
                buf.writeUtf(p.recipeHash, 64);
                buf.writeUtf(p.blobBaseUrl, 256);
                buf.writeVarInt(p.files.size());
                for (Map.Entry<String, String> e : p.files.entrySet()) {
                    buf.writeUtf(e.getKey(), 256);
                    buf.writeUtf(e.getValue(), 64);
                }
            },
            buf -> {
                String uuid = buf.readUtf(64);
                String key = buf.readUtf(128);
                String rHash = buf.readUtf(64);
                String baseUrl = buf.readUtf(256);
                int n = Math.min(buf.readVarInt(), 4096);
                Map<String, String> files = new LinkedHashMap<>(n);
                for (int i = 0; i < n; i++) {
                    files.put(buf.readUtf(256), buf.readUtf(64));
                }
                return new RecipeSyncPayload(uuid, key, rHash, baseUrl, files);
            }
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S: 客户端在 Figura UI 切换/清空模型或响应树形上传，上报文件哈希表以协商缺失 Blob */
    public record ClientAvatarChangedPayload(
        String modelId,
        String displayName,
        String recipeHash,
        long compressedSize,
        boolean cleared,
        boolean catalogUpload,
        Map<String, String> files
    ) implements CustomPacketPayload {
        public static final Type<ClientAvatarChangedPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("lumina_models", "client_avatar_changed_v2"));
        public static final StreamCodec<RegistryFriendlyByteBuf, ClientAvatarChangedPayload> CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeUtf(p.modelId == null ? "" : p.modelId, 128);
                buf.writeUtf(p.displayName == null ? "" : p.displayName, 128);
                buf.writeUtf(p.recipeHash == null ? "" : p.recipeHash, 64);
                buf.writeVarLong(p.compressedSize);
                buf.writeBoolean(p.cleared);
                buf.writeBoolean(p.catalogUpload);
                buf.writeVarInt(p.files.size());
                for (Map.Entry<String, String> e : p.files.entrySet()) {
                    buf.writeUtf(e.getKey(), 256);
                    buf.writeUtf(e.getValue(), 64);
                }
            },
            buf -> {
                String id = buf.readUtf(128);
                String name = buf.readUtf(128);
                String rHash = buf.readUtf(64);
                long cSize = buf.readVarLong();
                boolean cleared = buf.readBoolean();
                boolean catalogUpload = buf.readBoolean();
                int n = Math.min(buf.readVarInt(), 4096);
                Map<String, String> files = new LinkedHashMap<>(n);
                for (int i = 0; i < n; i++) {
                    files.put(buf.readUtf(256), buf.readUtf(64));
                }
                return new ClientAvatarChangedPayload(id, name, rHash, cSize, cleared, catalogUpload, files);
            }
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** S2C: 服务端告知客户端仅需上传的缺失 Blob 哈希列表 */
    public record BlobUploadPlanPayload(
        String sessionId,
        String modelId,
        List<String> missingHashes,
        int chunkSize
    ) implements CustomPacketPayload {
        public static final Type<BlobUploadPlanPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("lumina_models", "blob_upload_plan_v2"));
        public static final StreamCodec<RegistryFriendlyByteBuf, BlobUploadPlanPayload> CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeUtf(p.sessionId, 64);
                buf.writeUtf(p.modelId, 128);
                buf.writeVarInt(p.missingHashes.size());
                for (String h : p.missingHashes) buf.writeUtf(h, 64);
                buf.writeVarInt(p.chunkSize);
            },
            buf -> {
                String sid = buf.readUtf(64);
                String mid = buf.readUtf(128);
                int n = Math.min(buf.readVarInt(), 4096);
                List<String> list = new ArrayList<>(n);
                for (int i = 0; i < n; i++) list.add(buf.readUtf(64));
                int cs = buf.readVarInt();
                return new BlobUploadPlanPayload(sid, mid, list, cs);
            }
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S: 客户端上传单个 gzip 压缩 Blob 的分片 */
    public record BlobChunkPayload(
        String sessionId,
        String blobHash,
        int index,
        int total,
        byte[] data
    ) implements CustomPacketPayload {
        public static final Type<BlobChunkPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("lumina_models", "blob_chunk_v2"));
        public static final StreamCodec<RegistryFriendlyByteBuf, BlobChunkPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.STRING_UTF8, BlobChunkPayload::sessionId,
            ByteBufCodecs.STRING_UTF8, BlobChunkPayload::blobHash,
            ByteBufCodecs.VAR_INT, BlobChunkPayload::index,
            ByteBufCodecs.VAR_INT, BlobChunkPayload::total,
            ByteBufCodecs.byteArray(64 * 1024), BlobChunkPayload::data,
            BlobChunkPayload::new
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** S2C: 服务端请求客户端为树形 /model upload 扫描本地目录并上报文件哈希表 */
    public record CatalogScanRequestPayload(String targetRef, String displayName) implements CustomPacketPayload {
        public static final Type<CatalogScanRequestPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("lumina_models", "catalog_scan_req_v2"));
        public static final StreamCodec<RegistryFriendlyByteBuf, CatalogScanRequestPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.STRING_UTF8, CatalogScanRequestPayload::targetRef,
            ByteBufCodecs.STRING_UTF8, CatalogScanRequestPayload::displayName,
            CatalogScanRequestPayload::new
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S: 客户端上报合并后的 Figura Ping（带 stateful 标志区分状态快照 vs 一次性事件） */
    public record PingC2SPayload(int pingId, boolean stateful, byte[] data) implements CustomPacketPayload {
        public static final Type<PingC2SPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("lumina_models", "ping_c2s_v2"));
        public static final StreamCodec<RegistryFriendlyByteBuf, PingC2SPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.VAR_INT, PingC2SPayload::pingId,
            ByteBufCodecs.BOOL, PingC2SPayload::stateful,
            ByteBufCodecs.byteArray(2048), PingC2SPayload::data,
            PingC2SPayload::new
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** S2C: 服务端向可见观察者实时转发单个 Ping */
    public record PingS2CPayload(String senderUuid, int pingId, byte[] data) implements CustomPacketPayload {
        public static final Type<PingS2CPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("lumina_models", "ping_s2c_v2"));
        public static final StreamCodec<RegistryFriendlyByteBuf, PingS2CPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.STRING_UTF8, PingS2CPayload::senderUuid,
            ByteBufCodecs.VAR_INT, PingS2CPayload::pingId,
            ByteBufCodecs.byteArray(2048), PingS2CPayload::data,
            PingS2CPayload::new
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** S2C: 服务端在 START_TRACKING 或 /model refresh 时批量下发玩家当前模型状态快照 */
    public record PingSnapshotPayload(String senderUuid, Map<Integer, byte[]> states) implements CustomPacketPayload {
        public static final Type<PingSnapshotPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("lumina_models", "ping_snapshot_v2"));
        public static final StreamCodec<RegistryFriendlyByteBuf, PingSnapshotPayload> CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeUtf(p.senderUuid, 64);
                buf.writeVarInt(p.states.size());
                for (Map.Entry<Integer, byte[]> e : p.states.entrySet()) {
                    buf.writeVarInt(e.getKey());
                    byte[] val = e.getValue() == null ? new byte[0] : e.getValue();
                    buf.writeVarInt(val.length);
                    buf.writeBytes(val);
                }
            },
            buf -> {
                String uuid = buf.readUtf(64);
                int n = Math.min(buf.readVarInt(), 256);
                Map<Integer, byte[]> map = new LinkedHashMap<>(n);
                for (int i = 0; i < n; i++) {
                    int id = buf.readVarInt();
                    int len = Math.min(Math.max(buf.readVarInt(), 0), 2048);
                    byte[] bytes = new byte[len];
                    buf.readBytes(bytes);
                    map.put(id, bytes);
                }
                return new PingSnapshotPayload(uuid, map);
            }
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** S2C: 兜底刷新指令（/model refresh），触发客户端强制重扫自身模型并重推状态 */
    public record RefreshRequestPayload(boolean forceSelfRescan) implements CustomPacketPayload {
        public static final Type<RefreshRequestPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("lumina_models", "refresh_req_v2"));
        public static final StreamCodec<RegistryFriendlyByteBuf, RefreshRequestPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.BOOL, RefreshRequestPayload::forceSelfRescan,
            RefreshRequestPayload::new
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public static void registerAll() {
        PayloadTypeRegistry.playS2C().register(CheckRequestPayload.TYPE, CheckRequestPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(ModelSyncPayload.TYPE, ModelSyncPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(RecipeSyncPayload.TYPE, RecipeSyncPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(PlayerClearPayload.TYPE, PlayerClearPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(UploadReadyPayload.TYPE, UploadReadyPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(UploadResultPayload.TYPE, UploadResultPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(BlobUploadPlanPayload.TYPE, BlobUploadPlanPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(CatalogScanRequestPayload.TYPE, CatalogScanRequestPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(PingS2CPayload.TYPE, PingS2CPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(PingSnapshotPayload.TYPE, PingSnapshotPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(RefreshRequestPayload.TYPE, RefreshRequestPayload.CODEC);

        PayloadTypeRegistry.playC2S().register(CheckReportPayload.TYPE, CheckReportPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(ApplyReportPayload.TYPE, ApplyReportPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(UploadChunkPayload.TYPE, UploadChunkPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(UploadAbortPayload.TYPE, UploadAbortPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(ClientAvatarChangedPayload.TYPE, ClientAvatarChangedPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(BlobChunkPayload.TYPE, BlobChunkPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(PingC2SPayload.TYPE, PingC2SPayload.CODEC);
    }
}
