using System;
using System.Collections.Generic;
using System.IO;
using System.IO.Compression;
using System.Net;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Threading.Tasks;
using System.Web.Script.Serialization;

namespace LuminaModelsInstaller
{
    public static class ModSyncService
    {
        public const string DefaultManifestUrl = "https://example.com/mc-models/manifest.json";

        private static readonly HttpClient Http = new HttpClient
        {
            Timeout = TimeSpan.FromSeconds(45)
        };

        private static readonly string ConfigFilePath = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
            "LuminaModels",
            "installer-config.json");

        static ModSyncService()
        {
            ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12 | SecurityProtocolType.Tls11 | SecurityProtocolType.Tls;
            Http.DefaultRequestHeaders.UserAgent.ParseAdd("LuminaModels-Installer/2.0");
        }

        public static SavedInstallerConfig LoadConfig()
        {
            try
            {
                if (File.Exists(ConfigFilePath))
                {
                    string json = File.ReadAllText(ConfigFilePath, Encoding.UTF8);
                    var cfg = new JavaScriptSerializer().Deserialize<SavedInstallerConfig>(json);
                    if (cfg != null) return cfg;
                }
            }
            catch { }
            return new SavedInstallerConfig { manifestUrl = DefaultManifestUrl };
        }

        public static void SaveConfig(SavedInstallerConfig cfg)
        {
            try
            {
                string dir = Path.GetDirectoryName(ConfigFilePath);
                if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
                string json = new JavaScriptSerializer().Serialize(cfg);
                File.WriteAllText(ConfigFilePath, json, Encoding.UTF8);
            }
            catch { }
        }

        public static async Task<RemoteManifest> FetchManifestAsync(string url)
        {
            string target = string.IsNullOrWhiteSpace(url) ? DefaultManifestUrl : url.Trim();
            string sep = target.Contains("?") ? "&" : "?";
            string raw = await Http.GetStringAsync(target + sep + "t=" + DateTimeOffset.UtcNow.ToUnixTimeSeconds());
            var manifest = new JavaScriptSerializer().Deserialize<RemoteManifest>(raw);
            if (manifest == null) throw new InvalidOperationException("服务器清单解析失败");
            if (string.IsNullOrWhiteSpace(manifest.minecraftVersion)) manifest.minecraftVersion = "1.21.4";
            if (string.IsNullOrWhiteSpace(manifest.minFabricLoader)) manifest.minFabricLoader = "0.16.0";
            if (manifest.requiredMods == null) manifest.requiredMods = new List<ModItem>();
            if (manifest.optionalMods == null) manifest.optionalMods = new List<ModItem>();
            return manifest;
        }

        public class InstalledJarInfo
        {
            public string FilePath { get; set; }
            public string FileName { get; set; }
            public string ModId { get; set; }
            public string Version { get; set; }
            public string Sha256 { get; set; }
        }

        public static List<InstalledJarInfo> ScanModsDirectory(string modsDir)
        {
            var list = new List<InstalledJarInfo>();
            if (string.IsNullOrWhiteSpace(modsDir) || !Directory.Exists(modsDir)) return list;

            foreach (string file in Directory.GetFiles(modsDir, "*.jar"))
            {
                var info = new InstalledJarInfo
                {
                    FilePath = file,
                    FileName = Path.GetFileName(file),
                    Sha256 = ComputeFileSha256(file)
                };
                ReadFabricModMeta(file, info);
                list.Add(info);
            }
            return list;
        }

        public static List<ModCompareRow> Compare(RemoteManifest manifest, string modsDir)
        {
            var installed = ScanModsDirectory(modsDir);
            var rows = new List<ModCompareRow>();

            foreach (var item in manifest.requiredMods)
            {
                rows.Add(CompareOne(item, true, installed));
            }
            foreach (var item in manifest.optionalMods)
            {
                rows.Add(CompareOne(item, false, installed));
            }
            return rows;
        }

        private static ModCompareRow CompareOne(ModItem remote, bool required, List<InstalledJarInfo> installed)
        {
            var row = new ModCompareRow
            {
                Remote = remote,
                IsRequired = required,
                State = ModSyncState.Missing
            };

            string remoteSha = (remote.sha256 ?? "").Trim().ToLowerInvariant();

            // 1. 按精确 SHA-256 匹配
            if (remoteSha.Length == 64)
            {
                foreach (var jar in installed)
                {
                    if (string.Equals(jar.Sha256, remoteSha, StringComparison.OrdinalIgnoreCase))
                    {
                        row.State = ModSyncState.UpToDate;
                        row.InstalledFile = jar.FileName;
                        row.InstalledVersion = jar.Version;
                        return row;
                    }
                }
            }

            // 2. 按 fabric.mod.json 的 modId 或文件名匹配（防降级：先比对版本号，再判断哈希）
            foreach (var jar in installed)
            {
                bool idMatch = !string.IsNullOrEmpty(remote.id) && !string.IsNullOrEmpty(jar.ModId)
                    && string.Equals(jar.ModId, remote.id, StringComparison.OrdinalIgnoreCase);
                bool fileMatch = !string.IsNullOrEmpty(remote.file)
                    && string.Equals(jar.FileName, remote.file, StringComparison.OrdinalIgnoreCase);
                if (!idMatch && !fileMatch) continue;

                row.InstalledFile = jar.FileName;
                row.InstalledVersion = jar.Version;

                if (string.IsNullOrEmpty(remoteSha) && fileMatch)
                {
                    row.State = ModSyncState.UpToDate;
                    return row;
                }

                bool isSelfMod = string.Equals(remote.id, "lumina_models", StringComparison.OrdinalIgnoreCase);
                if (!string.IsNullOrWhiteSpace(jar.Version) && !string.IsNullOrWhiteSpace(remote.version))
                {
                    int cmp = VersionUtil.Compare(jar.Version, remote.version);
                    if (cmp > 0)
                    {
                        row.State = ModSyncState.LocalNewer;
                        return row;
                    }
                    if (cmp == 0)
                    {
                        row.State = isSelfMod ? ModSyncState.NeedsUpdate : ModSyncState.DifferentBuildSameVersion;
                        return row;
                    }
                    row.State = ModSyncState.NeedsUpdate;
                    return row;
                }

                row.State = isSelfMod ? ModSyncState.NeedsUpdate : ModSyncState.DifferentBuildSameVersion;
                return row;
            }

            return row;
        }

        public static async Task SyncModAsync(ModCompareRow row, string modsDir, Action<string> log)
        {
            Directory.CreateDirectory(modsDir);
            ModItem remote = row.Remote;
            string destPath = Path.Combine(modsDir, remote.file);
            string tmpPath = destPath + ".lumina.tmp";

            log("正在下载：" + remote.name + " (" + remote.file + ") ...");
            using (var resp = await Http.GetAsync(remote.url, HttpCompletionOption.ResponseHeadersRead))
            {
                resp.EnsureSuccessStatusCode();
                string mediaType = resp.Content.Headers.ContentType != null
                    ? (resp.Content.Headers.ContentType.MediaType ?? "")
                    : "";
                if (mediaType.StartsWith("text/", StringComparison.OrdinalIgnoreCase))
                {
                    throw new InvalidOperationException("服务器返回了非 Mod 文件 (" + mediaType + ")");
                }

                using (var src = await resp.Content.ReadAsStreamAsync())
                using (var dst = File.Create(tmpPath))
                {
                    await src.CopyToAsync(dst);
                }
            }

            string expectedSha = (remote.sha256 ?? "").Trim().ToLowerInvariant();
            if (expectedSha.Length == 64)
            {
                string actualSha = ComputeFileSha256(tmpPath);
                if (!string.Equals(actualSha, expectedSha, StringComparison.OrdinalIgnoreCase))
                {
                    try { File.Delete(tmpPath); } catch { }
                    throw new InvalidOperationException("文件 SHA-256 校验失败，已中止写入 (" + remote.file + ")");
                }
            }

            // 清理同 modId 的旧版本 jar（防止双版本冲突）
            foreach (var jar in ScanModsDirectory(modsDir))
            {
                bool sameModId = !string.IsNullOrEmpty(remote.id) && !string.IsNullOrEmpty(jar.ModId)
                    && string.Equals(jar.ModId, remote.id, StringComparison.OrdinalIgnoreCase);
                bool sameFile = string.Equals(jar.FileName, remote.file, StringComparison.OrdinalIgnoreCase);
                if (sameModId && !sameFile)
                {
                    try
                    {
                        File.Delete(jar.FilePath);
                        log("已清理旧版本：" + jar.FileName);
                    }
                    catch (IOException)
                    {
                        throw new InvalidOperationException("无法删除旧版本 " + jar.FileName + "（游戏正在占用该文件，请先关闭 Minecraft 后重试）");
                    }
                }
            }

            try
            {
                if (File.Exists(destPath)) File.Delete(destPath);
                File.Move(tmpPath, destPath);
            }
            catch (IOException)
            {
                try { File.Delete(tmpPath); } catch { }
                throw new InvalidOperationException("无法写入 " + remote.file + "（游戏正在占用该文件，请先关闭 Minecraft 后重试）");
            }

            log("✔ 已完成：" + remote.file);
        }

        private static void ReadFabricModMeta(string jarPath, InstalledJarInfo info)
        {
            try
            {
                using (var zip = ZipFile.OpenRead(jarPath))
                {
                    var entry = zip.GetEntry("fabric.mod.json");
                    if (entry == null) return;
                    using (var reader = new StreamReader(entry.Open(), Encoding.UTF8))
                    {
                        string raw = reader.ReadToEnd();
                        var dict = new JavaScriptSerializer().Deserialize<Dictionary<string, object>>(raw);
                        if (dict == null) return;
                        object idObj, verObj;
                        if (dict.TryGetValue("id", out idObj) && idObj != null) info.ModId = idObj.ToString();
                        if (dict.TryGetValue("version", out verObj) && verObj != null) info.Version = verObj.ToString();
                    }
                }
            }
            catch { }
        }

        private static string ComputeFileSha256(string path)
        {
            try
            {
                using (var sha = SHA256.Create())
                using (var fs = File.OpenRead(path))
                {
                    byte[] hash = sha.ComputeHash(fs);
                    var sb = new StringBuilder(hash.Length * 2);
                    foreach (byte b in hash) sb.Append(b.ToString("x2"));
                    return sb.ToString();
                }
            }
            catch
            {
                return "";
            }
        }
    }
}
