package com.lumina.models.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 服务端配置与持久化管理（兼容 v1.0.0 线上 config.json / selections.json）。
 */
public class ModelConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaModels");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();

    private static final Pattern MODEL_ID_PATTERN = Pattern.compile("[A-Za-z0-9_.-]{1,48}");
    private static final Path DIR = FabricLoader.getInstance().getConfigDir().resolve("lumina_models");
    private static final Path CONFIG_FILE = DIR.resolve("config.json");
    private static final Path SELECTIONS_FILE = DIR.resolve("selections.json");

    public String baseUrl = "https://example.com/mc-models";
    public String permissionNode = "lumina.model.use";
    public String adminPermissionNode = "lumina.model.admin";
    public List<String> allowedGroups = new ArrayList<>(List.of("op"));
    /** 上传功能把模型推到这台下载源（需要主机上有一把免密 key） */
    public String cdnHost = "user@your-cdn-host";
    public String cdnRoot = "/var/www/mc-models";
    public String cdnSshKey = "/path/to/id_cdn";
    public int uploadMaxBytes = 16 * 1024 * 1024;
    /** 解压后总大小上限（默认 64 MB，防 Zip Bomb） */
    public long uploadMaxUncompressedBytes = 64L * 1024L * 1024L;
    /** 0 级上限：服务端/CDN 所有模型资源（含可信库与自动同步）总量硬上限，默认 512 MB */
    public long tier0GlobalMaxBytes = 512L * 1024L * 1024L;
    /** 1 级上限：单个自动同步模型硬拒上限（超出不保存、静默拒绝同步），默认 16 MB */
    public long tier1MaxBytes = 16L * 1024L * 1024L;
    /** 2 级上限：全自动免确认同步上限（超出则保存，但需对方 /model consent 放行），默认 4 MB */
    public long tier2AutoSyncMaxBytes = 4L * 1024L * 1024L;
    /** 目标环境约束（供服务端检测与阶段二下载器解耦校验使用） */
    public String minecraftVersion = "1.21.4";
    public String minFabricLoader = "0.16.0";
    /** Windows 原生 GUI 下载器直链（留空则默认 baseUrl + "/LuminaModels-Installer.exe"） */
    public String installerUrl = "";
    /** 进服缺失必要 Mod 时是否自动弹出引导 */
    public boolean notifyOnJoinMissingMods = true;

    /** 兼容旧版扁平列表 */
    public List<ModelEntry> models = new ArrayList<>();
    /** v2.1 树形模型库：模型族 (Family) -> 版本/变体 (Variant) */
    public List<FamilyEntry> families = new ArrayList<>();
    public List<ModDownloadEntry> requiredMods = new ArrayList<>();
    public List<ModDownloadEntry> optionalMods = new ArrayList<>();

    public static final Map<UUID, String> SELECTIONS = new ConcurrentHashMap<>();
    /** lowercase modelId -> sha256 hex，用于随 ModelSyncPayload 下发精确哈希 */
    private static final Map<String, String> MODEL_HASHES = new ConcurrentHashMap<>();
    private static volatile ModelConfig INSTANCE = new ModelConfig();

    public static class ModelEntry {
        public String id;
        public String name;
        public String file;
        public String sha256;

        public ModelEntry() {}

        public ModelEntry(String id, String name, String file) {
            this(id, name, file, null);
        }

        public ModelEntry(String id, String name, String file, String sha256) {
            this.id = id;
            this.name = name;
            this.file = file;
            this.sha256 = sha256;
        }
    }

    public static class FamilyEntry {
        public String id;
        public String name;
        public String defaultVariantId;
        public List<VariantEntry> variants = new ArrayList<>();

        public FamilyEntry() {}

        public FamilyEntry(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    public static class VariantEntry {
        public String id;
        public String name;
        /** 旧版整包 zip 文件名（向后兼容） */
        public String file;
        public String sha256;
        /** v2.1 文件级内容寻址配方哈希与文件表 (relPath -> blobSha256) */
        public String recipeHash;
        public long compressedSize;
        public Map<String, String> files = new LinkedHashMap<>();

        public VariantEntry() {}

        public boolean isBlobBased() {
            return recipeHash != null && !recipeHash.isBlank() && files != null && !files.isEmpty();
        }
    }

    public record ResolvedVariant(FamilyEntry family, VariantEntry variant) {
        public String fullKey() {
            return family.id + "/" + variant.id;
        }
    }

    public static class ModDownloadEntry {
        public String id;
        public String name;
        public String file;
        public String version;

        public ModDownloadEntry() {}

        public ModDownloadEntry(String id, String name, String file) {
            this(id, name, file, null);
        }

        public ModDownloadEntry(String id, String name, String file, String version) {
            this.id = id;
            this.name = name;
            this.file = file;
            this.version = version;
        }
    }

    public static ModelConfig get() {
        return INSTANCE;
    }

    public static Path dir() {
        return DIR;
    }

    public static boolean isValidModelId(String id) {
        return id != null && MODEL_ID_PATTERN.matcher(id).matches();
    }

    public static void load() {
        try {
            Files.createDirectories(DIR);
            if (Files.exists(CONFIG_FILE)) {
                String json = Files.readString(CONFIG_FILE, StandardCharsets.UTF_8);
                ModelConfig loaded = GSON.fromJson(json, ModelConfig.class);
                if (loaded != null) {
                    loaded.normalizeDefaults();
                    INSTANCE = loaded;
                }
            } else {
                INSTANCE = createDefault();
                saveConfig();
            }
            loadSelections();
            ConsentStore.load();
            refreshModelHashes();
        } catch (Exception e) {
            LOGGER.error("[LuminaModels] Failed to load lumina_models config", e);
            INSTANCE = createDefault();
        }
    }

    private void normalizeDefaults() {
        if (baseUrl == null || baseUrl.isBlank()) baseUrl = "https://example.com/mc-models";
        while (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        if (permissionNode == null || permissionNode.isBlank()) permissionNode = "lumina.model.use";
        if (adminPermissionNode == null || adminPermissionNode.isBlank()) adminPermissionNode = "lumina.model.admin";
        if (allowedGroups == null) allowedGroups = new ArrayList<>(List.of("op"));
        if (uploadMaxBytes <= 0) uploadMaxBytes = 16 * 1024 * 1024;
        if (uploadMaxUncompressedBytes <= 0) uploadMaxUncompressedBytes = 64L * 1024L * 1024L;
        if (tier0GlobalMaxBytes <= 0) tier0GlobalMaxBytes = 512L * 1024L * 1024L;
        if (tier1MaxBytes <= 0) tier1MaxBytes = 16L * 1024L * 1024L;
        if (tier2AutoSyncMaxBytes <= 0) tier2AutoSyncMaxBytes = 4L * 1024L * 1024L;
        if (minecraftVersion == null || minecraftVersion.isBlank()) minecraftVersion = "1.21.4";
        if (minFabricLoader == null || minFabricLoader.isBlank()) minFabricLoader = "0.16.0";
        if (installerUrl == null) installerUrl = "";
        if (models == null) models = new ArrayList<>();
        if (families == null) families = new ArrayList<>();
        if (requiredMods == null) requiredMods = new ArrayList<>();
        if (optionalMods == null) optionalMods = new ArrayList<>();
        migrateFlatModelsToTreeIfEmpty();
    }

    /** 首次升级到 v2.1 时，将旧版扁平 models 各自保留为独立的一级节点（不按前缀自动合并）。 */
    private void migrateFlatModelsToTreeIfEmpty() {
        if (!families.isEmpty() || models.isEmpty()) return;
        for (ModelEntry m : models) {
            if (m == null || m.id == null || m.id.isBlank()) continue;
            String famId = m.id;
            String famName = (m.name != null && !m.name.isBlank()) ? m.name : m.id;
            FamilyEntry fam = new FamilyEntry(famId, famName);
            VariantEntry v = new VariantEntry();
            v.id = m.id;
            v.name = famName;
            v.file = m.file;
            v.sha256 = m.sha256;
            fam.variants.add(v);
            fam.defaultVariantId = v.id;
            families.add(fam);
        }
    }

    public static String inferFamilyPrefix(String rawId) {
        if (rawId == null || rawId.isBlank()) return "Default";
        int sep = rawId.indexOf('/');
        if (sep > 0) return rawId.substring(0, sep);
        int under = rawId.indexOf('_');
        if (under > 0) return rawId.substring(0, under);
        return rawId;
    }

    public FamilyEntry findFamily(String familyId) {
        if (familyId == null) return null;
        for (FamilyEntry f : families) {
            if (f.id != null && f.id.equalsIgnoreCase(familyId)) return f;
        }
        return null;
    }

    /** 支持 "familyId/variantId" 或扁平 "variantId" 精确查找树形可信模型。 */
    public ResolvedVariant findVariant(String ref) {
        if (ref == null || ref.isBlank()) return null;
        int slash = ref.indexOf('/');
        if (slash > 0 && slash < ref.length() - 1) {
            String fid = ref.substring(0, slash);
            String vid = ref.substring(slash + 1);
            FamilyEntry f = findFamily(fid);
            if (f != null) {
                for (VariantEntry v : f.variants) {
                    if (v.id != null && v.id.equalsIgnoreCase(vid)) {
                        return new ResolvedVariant(f, v);
                    }
                }
            }
            return null;
        }
        for (FamilyEntry f : families) {
            for (VariantEntry v : f.variants) {
                if (v.id != null && v.id.equalsIgnoreCase(ref)) {
                    return new ResolvedVariant(f, v);
                }
            }
        }
        return null;
    }

    /**
     * 基于文件哈希重合度自动识别同源模型族：
     * 比较贴图 (.png)、音频 (.ogg/.wav) 与几何 (.bbmodel) 的 blob 哈希集合；
     * 若命中任意非脚本资源文件重合率 >= 40% 或共享 >= 2 个资源文件，则归入该 Family。
     */
    public FamilyEntry findHomologousFamily(Map<String, String> incomingFiles) {
        if (incomingFiles == null || incomingFiles.isEmpty()) return null;
        java.util.Set<String> incomingAssets = extractAssetHashes(incomingFiles);
        if (incomingAssets.isEmpty()) return null;

        FamilyEntry best = null;
        double bestScore = 0.0;
        for (FamilyEntry fam : families) {
            for (VariantEntry v : fam.variants) {
                if (!v.isBlobBased()) continue;
                java.util.Set<String> existingAssets = extractAssetHashes(v.files);
                if (existingAssets.isEmpty()) continue;
                int shared = 0;
                for (String h : incomingAssets) {
                    if (existingAssets.contains(h)) shared++;
                }
                double ratio = (double) shared / Math.max(incomingAssets.size(), existingAssets.size());
                if ((shared >= 2 || ratio >= 0.4) && ratio > bestScore) {
                    bestScore = ratio;
                    best = fam;
                }
            }
        }
        return best;
    }

    private static java.util.Set<String> extractAssetHashes(Map<String, String> files) {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (Map.Entry<String, String> e : files.entrySet()) {
            String p = e.getKey().toLowerCase(Locale.ROOT);
            if (p.endsWith(".png") || p.endsWith(".ogg") || p.endsWith(".wav") || p.endsWith(".bbmodel")) {
                out.add(e.getValue());
            }
        }
        return out;
    }

    /** 上架/更新一个基于 Blob 的树形模型版本；返回 true 表示新增。 */
    public boolean upsertTreeVariant(String familyId, String familyName, String variantId, String displayName,
                                     String recipeHash, long compressedSize, Map<String, String> files) {
        FamilyEntry fam = findFamily(familyId);
        if (fam == null) {
            fam = new FamilyEntry(familyId, familyName != null && !familyName.isBlank() ? familyName : familyId);
            families.add(fam);
        }
        VariantEntry target = null;
        for (VariantEntry v : fam.variants) {
            if (v.id != null && v.id.equalsIgnoreCase(variantId)) {
                target = v;
                break;
            }
        }
        boolean added = (target == null);
        if (added) {
            target = new VariantEntry();
            target.id = variantId;
            fam.variants.add(target);
        }
        target.name = displayName != null && !displayName.isBlank() ? displayName : variantId;
        target.recipeHash = recipeHash;
        target.compressedSize = compressedSize;
        target.files = new LinkedHashMap<>(files);
        if (fam.defaultVariantId == null || fam.defaultVariantId.isBlank()) {
            fam.defaultVariantId = target.id;
        }
        return added;
    }

    public String getBlobBaseUrl() {
        return baseUrl + "/blobs";
    }

    private static ModelConfig createDefault() {
        ModelConfig cfg = new ModelConfig();

        cfg.requiredMods.add(new ModDownloadEntry("figura", "Figura 0.1.6 (Required Model Renderer)", "figura-0.1.6+1.21.4-fabric-mc.jar", "0.1.6+1.21.4"));
        cfg.requiredMods.add(new ModDownloadEntry("lumina_models", "LuminaModels (Required Sync & Distribution)", "lumina-models-2.2.1.jar", "2.2.1"));
        return cfg;
    }

    public static synchronized void saveConfig() {
        try {
            Files.createDirectories(DIR);
            Files.writeString(CONFIG_FILE, GSON.toJson(INSTANCE), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.error("[LuminaModels] Failed to save lumina_models config", e);
        }
    }

    public static void loadSelections() {
        SELECTIONS.clear();
        if (!Files.exists(SELECTIONS_FILE)) return;
        try {
            String json = Files.readString(SELECTIONS_FILE, StandardCharsets.UTF_8);
            Type type = new TypeToken<Map<String, String>>() {}.getType();
            Map<String, String> raw = GSON.fromJson(json, type);
            if (raw != null) {
                for (Map.Entry<String, String> e : raw.entrySet()) {
                    try {
                        if (e.getValue() != null && !e.getValue().isBlank()) {
                            SELECTIONS.put(UUID.fromString(e.getKey()), e.getValue());
                        }
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.error("[LuminaModels] Failed to load selections", e);
        }
    }

    public static synchronized void saveSelections() {
        try {
            Files.createDirectories(DIR);
            Map<String, String> out = new LinkedHashMap<>();
            SELECTIONS.forEach((k, v) -> out.put(k.toString(), v));
            Files.writeString(SELECTIONS_FILE, GSON.toJson(out), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.error("[LuminaModels] Failed to save selections", e);
        }
    }

    /** 刷新模型 SHA-256 缓存：优先读取 config/uploads，再异步拉取 CDN manifest.json 补齐。 */
    public static void refreshModelHashes() {
        ModelConfig cfg = INSTANCE;
        MODEL_HASHES.clear();

        Path uploadsDir = DIR.resolve("uploads");
        for (ModelEntry m : cfg.models) {
            if (m == null || m.id == null) continue;
            if (m.sha256 != null && m.sha256.length() == 64) {
                MODEL_HASHES.put(m.id.toLowerCase(Locale.ROOT), m.sha256.toLowerCase(Locale.ROOT));
                continue;
            }
            Path localZip = uploadsDir.resolve(m.file != null ? m.file : (m.id + ".zip"));
            if (Files.isRegularFile(localZip)) {
                try {
                    String hex = sha256Hex(Files.readAllBytes(localZip));
                    MODEL_HASHES.put(m.id.toLowerCase(Locale.ROOT), hex);
                } catch (Exception e) {
                    LOGGER.warn("[LuminaModels] Failed to hash local upload {}: {}", localZip, e.toString());
                }
            }
        }

        // 异步从 CDN manifest.json 补齐尚未缓存的 sha256（不阻塞主线程启动/重载）
        String manifestUrl = cfg.baseUrl + "/manifest.json";
        CompletableFuture.runAsync(() -> {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(manifestUrl))
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() != 200) return;
                JsonObject root = JsonParser.parseString(resp.body()).getAsJsonObject();
                if (!root.has("models") || !root.get("models").isJsonArray()) return;
                JsonArray arr = root.getAsJsonArray("models");
                int loaded = 0;
                for (JsonElement el : arr) {
                    if (!el.isJsonObject()) continue;
                    JsonObject obj = el.getAsJsonObject();
                    if (!obj.has("id") || !obj.has("sha256")) continue;
                    String id = obj.get("id").getAsString();
                    String sha = obj.get("sha256").getAsString();
                    if (id != null && sha != null && sha.length() == 64) {
                        MODEL_HASHES.put(id.toLowerCase(Locale.ROOT), sha.toLowerCase(Locale.ROOT));
                        loaded++;
                    }
                }
                LOGGER.info("[LuminaModels] Synced {} model hash(es) from CDN manifest.json", loaded);
            } catch (Exception e) {
                LOGGER.debug("[LuminaModels] Could not fetch CDN manifest.json for hash cache: {}", e.toString());
            }
        });
    }

    public static void putModelHash(String modelId, String sha256) {
        if (modelId != null && sha256 != null && sha256.length() == 64) {
            MODEL_HASHES.put(modelId.toLowerCase(Locale.ROOT), sha256.toLowerCase(Locale.ROOT));
        }
    }

    public static String getModelHash(ModelEntry entry) {
        if (entry == null || entry.id == null) return "";
        String cached = MODEL_HASHES.get(entry.id.toLowerCase(Locale.ROOT));
        if (cached != null) return cached;
        return entry.sha256 != null ? entry.sha256.toLowerCase(Locale.ROOT) : "";
    }

    public static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    public ModelEntry findModel(String id) {
        if (id == null) return null;
        for (ModelEntry m : models) {
            if (m.id != null && m.id.equalsIgnoreCase(id)) return m;
        }
        return null;
    }

    /** 上传成功后登记/更新模型；返回 true 表示是新增。 */
    public boolean upsertModel(String id, String name, String file, String sha256) {
        putModelHash(id, sha256);
        ModelEntry existing = findModel(id);
        if (existing != null) {
            existing.name = name;
            existing.file = file;
            existing.sha256 = sha256;
            return false;
        }
        models.add(new ModelEntry(id, name, file, sha256));
        return true;
    }

    public String getModelUrl(ModelEntry entry) {
        return baseUrl + "/models/" + entry.file;
    }

    public String getModUrl(ModDownloadEntry entry) {
        return baseUrl + "/mods/" + entry.file;
    }

    public String getInstallerUrl() {
        if (installerUrl != null && !installerUrl.isBlank()) {
            return installerUrl;
        }
        return baseUrl + "/LuminaModels-Installer.exe";
    }

    public String getManifestUrl() {
        return baseUrl + "/manifest.json";
    }
}
