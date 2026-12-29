package com.lumina.models.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lumina.models.config.ModelConfig;
import com.lumina.models.network.ModPayloads;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 管理员模型上传、安全校验（含 Zip Bomb 解压上限）、本地备份与阿里云 CDN 自动发布。
 */
public final class UploadManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaModels");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    public static final int CHUNK_SIZE = 24 * 1024;
    private static final int MAX_CHUNKS = 4096;
    private static final int MAX_ZIP_ENTRIES = 20000;
    private static final long SESSION_TIMEOUT_MS = 5 * 60 * 1000L;

    private static final Map<UUID, Session> SESSIONS = new ConcurrentHashMap<>();

    private UploadManager() {}

    private static final class Session {
        final String modelId;
        final String displayName;
        final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        final long startedAt = System.currentTimeMillis();
        int received;
        int total = -1;

        Session(String modelId, String displayName) {
            this.modelId = modelId;
            this.displayName = displayName;
        }
    }

    public static void begin(ServerPlayer player, String targetId, String requestedName) {
        if (!ServerPlayNetworking.canSend(player, ModPayloads.UploadReadyPayload.TYPE)) {
            msg(player, "你尚未安装 LuminaModels 客户端组件，无法直接上传模型。", ChatFormatting.RED);
            return;
        }

        UUID uuid = player.getUUID();
        Session running = SESSIONS.get(uuid);
        if (running != null && System.currentTimeMillis() - running.startedAt < SESSION_TIMEOUT_MS) {
            msg(player, "你上一次的上传还没结束，请稍候。", ChatFormatting.RED);
            return;
        }
        SESSIONS.remove(uuid);

        String modelId;
        if (targetId == null || targetId.isBlank()) {
            modelId = ModelConfig.SELECTIONS.get(uuid);
            if (modelId == null || modelId.isBlank() || "none".equalsIgnoreCase(modelId)) {
                msg(player, "你当前没有选择模型；可以改用 /model upload <id> [显示名] 指定一个 id。", ChatFormatting.RED);
                return;
            }
        } else {
            if (!ModelConfig.isValidModelId(targetId)) {
                msg(player, "模型 id 只能包含字母/数字/下划线/点/短横线，长度 1-48。", ChatFormatting.RED);
                return;
            }
            modelId = targetId;
        }

        ModelConfig.ModelEntry entry = ModelConfig.get().findModel(modelId);
        String display = requestedName == null ? "" : requestedName.trim();
        if (display.isBlank()) display = entry != null && entry.name != null ? entry.name : modelId;
        if (display.length() > 64) display = display.substring(0, 64);

        SESSIONS.put(uuid, new Session(modelId, display));
        ServerPlayNetworking.send(player, new ModPayloads.UploadReadyPayload(
            modelId, display, CHUNK_SIZE, ModelConfig.get().uploadMaxBytes));
        msg(player, "开始上传「" + display + "」(" + modelId + ")，请保持在线不要切服…", ChatFormatting.GREEN);
        LOGGER.info("[LuminaModels] {} started model upload '{}'", player.getGameProfile().getName(), modelId);
    }

    public static void onChunk(ServerPlayer player, ModPayloads.UploadChunkPayload payload) {
        UUID uuid = player.getUUID();
        Session session = SESSIONS.get(uuid);
        if (session == null) return;

        if (System.currentTimeMillis() - session.startedAt > SESSION_TIMEOUT_MS) {
            abort(player, "上传会话超时");
            return;
        }
        if (!session.modelId.equals(payload.modelId())) {
            abort(player, "模型 id 与本次上传不匹配");
            return;
        }
        if (session.total < 0) {
            if (payload.total() <= 0 || payload.total() > MAX_CHUNKS) {
                abort(player, "分片总数非法: " + payload.total());
                return;
            }
            session.total = payload.total();
        }
        if (payload.total() != session.total || payload.index() != session.received) {
            abort(player, "分片顺序异常 (index=" + payload.index() + ", expected=" + session.received + ")");
            return;
        }
        byte[] data = payload.data();
        if (data == null) data = new byte[0];
        if (data.length > CHUNK_SIZE) {
            abort(player, "单个分片过大");
            return;
        }
        if (session.buffer.size() + data.length > ModelConfig.get().uploadMaxBytes) {
            abort(player, "模型超过大小上限 (" + (ModelConfig.get().uploadMaxBytes / 1024 / 1024) + " MB)");
            return;
        }
        session.buffer.write(data, 0, data.length);
        session.received++;
        if (session.received >= session.total) {
            SESSIONS.remove(uuid);
            byte[] zip = session.buffer.toByteArray();
            finish(player, session, zip);
        }
    }

    public static void onAbort(ServerPlayer player, ModPayloads.UploadAbortPayload payload) {
        Session session = SESSIONS.remove(player.getUUID());
        if (session != null) {
            LOGGER.warn("[LuminaModels] {} aborted upload '{}': {}",
                player.getGameProfile().getName(), session.modelId, payload.reason());
            msg(player, "上传已取消: " + payload.reason(), ChatFormatting.YELLOW);
        }
    }

    public static void onDisconnect(UUID uuid) {
        SESSIONS.remove(uuid);
    }

    private static void finish(ServerPlayer player, Session session, byte[] zip) {
        MinecraftServer server = player.getServer();
        String who = player.getGameProfile().getName();
        long maxUncompressed = ModelConfig.get().uploadMaxUncompressedBytes;

        CompletableFuture.runAsync(() -> {
            try {
                validateZip(zip, maxUncompressed);
                String sha256 = ModelConfig.sha256Hex(zip);
                Path dir = ModelConfig.dir().resolve("uploads");
                Files.createDirectories(dir);
                Path local = dir.resolve(session.modelId + ".zip");
                Files.write(local, zip);
                LOGGER.info("[LuminaModels] {} uploaded '{}' ({} bytes, sha256={})",
                    who, session.modelId, zip.length, sha256);

                publish(session, local, sha256, zip.length);

                if (server != null) {
                    server.execute(() -> {
                        boolean added = ModelConfig.get().upsertModel(
                            session.modelId, session.displayName, session.modelId + ".zip", sha256);
                        ModelConfig.saveConfig();

                        ServerPlayer p = server.getPlayerList().getPlayer(player.getUUID());
                        if (p != null) {
                            msg(p, "上传成功：" + session.displayName + " (" + session.modelId + ")，已同步到下载源。",
                                ChatFormatting.GREEN);
                            ServerPlayNetworking.send(p, new ModPayloads.UploadResultPayload(true,
                                "上传成功：" + session.displayName + " (" + session.modelId + ")"));
                        }

                        ModelConfig.ModelEntry updatedEntry = ModelConfig.get().findModel(session.modelId);
                        SyncManager.broadcastHotReload(server, updatedEntry);

                        for (ServerPlayer online : server.getPlayerList().getPlayers()) {
                            online.sendSystemMessage(Component.literal(
                                "[LuminaModels] " + (added ? "新模型已上架: " : "模型已更新: ")
                                    + session.displayName + " (" + session.modelId + ")，用 /model 即可切换")
                                .withStyle(ChatFormatting.AQUA));
                        }
                    });
                }
            } catch (Exception e) {
                LOGGER.error("[LuminaModels] upload '{}' from {} failed", session.modelId, who, e);
                if (server != null) {
                    server.execute(() -> {
                        ServerPlayer p = server.getPlayerList().getPlayer(player.getUUID());
                        if (p != null) {
                            msg(p, "上传失败: " + e.getMessage(), ChatFormatting.RED);
                            ServerPlayNetworking.send(p, new ModPayloads.UploadResultPayload(false,
                                "上传失败: " + e.getMessage()));
                        }
                    });
                }
            }
        });
    }

    private static void publish(Session session, Path localZip, String sha256, long size) throws Exception {
        ModelConfig cfg = ModelConfig.get();
        String id = safeId(session.modelId);
        String remoteZip = "/tmp/lumina-" + id + ".zip";
        String remoteManifest = "/tmp/lumina-" + id + "-manifest.json";

        String manifest = buildManifest(cfg, session, sha256, size);
        Path manifestFile = ModelConfig.dir().resolve("uploads").resolve(id + "-manifest.json");
        Files.writeString(manifestFile, manifest, StandardCharsets.UTF_8);

        scp(cfg, localZip, cfg.cdnHost + ":" + remoteZip);
        scp(cfg, manifestFile, cfg.cdnHost + ":" + remoteManifest);

        String cmd = "install -m 755 '" + remoteZip + "' '" + cfg.cdnRoot + "/models/" + id + ".zip'"
            + " && install -m 644 '" + remoteManifest + "' '" + cfg.cdnRoot + "/manifest.json'";
        ssh(cfg, cmd);
        LOGGER.info("[LuminaModels] published '{}' to {} ({}/models/{}.zip)", id, cfg.cdnHost, cfg.cdnRoot, id);
    }

    private static String buildManifest(ModelConfig cfg, Session session, String sha256, long size) {
        JsonObject root = null;
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(cfg.getManifestUrl()))
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 200) {
                root = JsonParser.parseString(resp.body()).getAsJsonObject();
            } else {
                LOGGER.warn("[LuminaModels] manifest fetch returned {}", resp.statusCode());
            }
        } catch (Exception e) {
            LOGGER.warn("[LuminaModels] manifest fetch failed, building a fresh one: {}", e.toString());
        }
        if (root == null) {
            root = new JsonObject();
            root.addProperty("baseUrl", cfg.baseUrl);
        }

        // 保留并补充目标环境元数据，供阶段二解耦下载器校验
        root.addProperty("minecraftVersion", cfg.minecraftVersion);
        root.addProperty("minFabricLoader", cfg.minFabricLoader);

        JsonArray models;
        if (root.has("models") && root.get("models").isJsonArray()) {
            models = root.getAsJsonArray("models");
        } else {
            models = new JsonArray();
            root.add("models", models);
        }

        JsonObject entry = new JsonObject();
        entry.addProperty("id", session.modelId);
        entry.addProperty("name", session.displayName);
        entry.addProperty("url", cfg.baseUrl + "/models/" + safeId(session.modelId) + ".zip");
        entry.addProperty("sha256", sha256);
        entry.addProperty("size", size);

        boolean replaced = false;
        for (int i = 0; i < models.size(); i++) {
            JsonObject existing = models.get(i).getAsJsonObject();
            if (existing.has("id") && session.modelId.equalsIgnoreCase(existing.get("id").getAsString())) {
                models.set(i, entry);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            models.add(entry);
        }
        root.addProperty("version", Instant.now().toString());
        return GSON.toJson(root);
    }

    /** 校验 Zip 结构、路径安全、根目录 avatar.json、文件数与解压总体积（防 Zip Bomb）。 */
    private static void validateZip(byte[] zip, long maxUncompressedBytes) {
        boolean hasAvatarJson = false;
        int count = 0;
        long totalUncompressed = 0;
        byte[] buf = new byte[8192];

        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/');
                if (name.startsWith("/") || name.contains("../") || name.equals("..") || name.contains(":")) {
                    throw new IllegalArgumentException("压缩包包含非法路径: " + name);
                }
                if ("avatar.json".equals(name)) hasAvatarJson = true;
                if (++count > MAX_ZIP_ENTRIES) {
                    throw new IllegalArgumentException("压缩包内文件过多 (上限 " + MAX_ZIP_ENTRIES + ")");
                }
                if (!entry.isDirectory()) {
                    int n;
                    while ((n = zis.read(buf)) > 0) {
                        totalUncompressed += n;
                        if (totalUncompressed > maxUncompressedBytes) {
                            throw new IllegalArgumentException("压缩包解压后超过体积上限 ("
                                + (maxUncompressedBytes / 1024 / 1024) + " MB)");
                        }
                    }
                }
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("不是合法的 zip: " + e.getMessage());
        }
        if (!hasAvatarJson) {
            throw new IllegalArgumentException("压缩包根目录缺少 avatar.json（Figura 模型必须把 avatar.json 放在根目录）");
        }
    }

    private static String safeId(String id) {
        StringBuilder sb = new StringBuilder();
        for (char c : id.toCharArray()) {
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || c == '_' || c == '-' || c == '.') {
                sb.append(c);
            }
        }
        String out = sb.toString();
        return out.isEmpty() ? "model" : out;
    }

    private static void scp(ModelConfig cfg, Path local, String remote) throws Exception {
        run(Arrays.asList("scp",
            "-i", cfg.cdnSshKey,
            "-o", "StrictHostKeyChecking=no",
            "-o", "BatchMode=yes",
            "-o", "ConnectTimeout=10",
            local.toString(), remote), 180);
    }

    private static void ssh(ModelConfig cfg, String command) throws Exception {
        run(Arrays.asList("ssh",
            "-i", cfg.cdnSshKey,
            "-o", "StrictHostKeyChecking=no",
            "-o", "BatchMode=yes",
            "-o", "ConnectTimeout=10",
            cfg.cdnHost, command), 180);
    }

    private static void run(List<String> command, int timeoutSeconds) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("命令超时: " + command.get(0));
        }
        if (process.exitValue() != 0) {
            throw new IllegalStateException(command.get(0) + " 失败(" + process.exitValue() + "): " + output.trim());
        }
        if (!output.isBlank()) {
            LOGGER.info("[LuminaModels] {} -> {}", command.get(0), output.trim());
        }
    }

    private static void abort(ServerPlayer player, String reason) {
        SESSIONS.remove(player.getUUID());
        msg(player, "上传失败: " + reason, ChatFormatting.RED);
    }

    private static void msg(ServerPlayer player, String text, ChatFormatting color) {
        player.sendSystemMessage(Component.literal("[LuminaModels] " + text).withStyle(color));
    }
}
