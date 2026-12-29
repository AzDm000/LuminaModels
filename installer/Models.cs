using System;
using System.Collections.Generic;

namespace LuminaModelsInstaller
{
    public class RemoteManifest
    {
        public string version { get; set; }
        public string baseUrl { get; set; }
        public string minecraftVersion { get; set; }
        public string minFabricLoader { get; set; }
        public List<ModItem> requiredMods { get; set; }
        public List<ModItem> optionalMods { get; set; }
    }

    public class ModItem
    {
        public string id { get; set; }
        public string name { get; set; }
        public string file { get; set; }
        public string url { get; set; }
        public string sha256 { get; set; }
        public long size { get; set; }
        public string version { get; set; }
    }

    public class SavedInstallerConfig
    {
        public string savedInstancePath { get; set; }
        public string savedVersionName { get; set; }
        public string manifestUrl { get; set; }
    }

    public enum LoaderKind
    {
        Unknown,
        Vanilla,
        Fabric,
        OtherModLoader
    }

    public class DetectedInstance
    {
        public string GameDir { get; set; }
        public string ModsDir { get; set; }
        public string VersionName { get; set; }
        public string MinecraftVersion { get; set; }
        public string FabricLoaderVersion { get; set; }
        public LoaderKind Loader { get; set; }
        public string SourceHint { get; set; }
        public bool IsRunningProcess { get; set; }

        public bool MatchesRequirement(string requiredMc, string minFabric)
        {
            if (Loader != LoaderKind.Fabric) return false;
            if (!string.IsNullOrEmpty(requiredMc) && !string.IsNullOrEmpty(MinecraftVersion)
                && !string.Equals(MinecraftVersion, requiredMc, StringComparison.OrdinalIgnoreCase))
            {
                return false;
            }
            if (!string.IsNullOrEmpty(minFabric) && !string.IsNullOrEmpty(FabricLoaderVersion)
                && !VersionUtil.IsAtLeast(FabricLoaderVersion, minFabric))
            {
                return false;
            }
            return true;
        }

        public override string ToString()
        {
            string tag = Loader == LoaderKind.Fabric
                ? ("Fabric " + (string.IsNullOrEmpty(FabricLoaderVersion) ? "?" : FabricLoaderVersion))
                : (Loader == LoaderKind.Vanilla ? "原版 Vanilla" : (Loader == LoaderKind.OtherModLoader ? "非Fabric模组端" : "未知版本"));
            string run = IsRunningProcess ? "[运行中] " : "";
            string ver = string.IsNullOrEmpty(VersionName) ? GameDir : VersionName;
            return run + ver + " (" + tag + ") - " + GameDir;
        }
    }

    public enum ModSyncState
    {
        UpToDate,
        LocalNewer,
        DifferentBuildSameVersion,
        NeedsUpdate,
        Missing
    }

    public class ModCompareRow
    {
        public ModItem Remote { get; set; }
        public bool IsRequired { get; set; }
        public ModSyncState State { get; set; }
        public string InstalledFile { get; set; }
        public string InstalledVersion { get; set; }
    }

    public static class VersionUtil
    {
        public static bool IsAtLeast(string actual, string minRequired)
        {
            if (string.IsNullOrWhiteSpace(actual) || string.IsNullOrWhiteSpace(minRequired)) return true;
            return Compare(actual, minRequired) >= 0;
        }

        public static int Compare(string aVer, string bVer)
        {
            int[] a = Parse(aVer ?? "");
            int[] b = Parse(bVer ?? "");
            int len = Math.Max(a.Length, b.Length);
            for (int i = 0; i < len; i++)
            {
                int av = i < a.Length ? a[i] : 0;
                int bv = i < b.Length ? b[i] : 0;
                if (av != bv) return av > bv ? 1 : -1;
            }
            return 0;
        }

        private static int[] Parse(string ver)
        {
            int cut = ver.IndexOfAny(new[] { '+', '-' });
            string core = cut >= 0 ? ver.Substring(0, cut) : ver;
            string[] parts = core.Split('.');
            int[] nums = new int[parts.Length];
            for (int i = 0; i < parts.Length; i++)
            {
                string digits = "";
                foreach (char c in parts[i])
                {
                    if (char.IsDigit(c)) digits += c;
                }
                int val;
                nums[i] = int.TryParse(digits, out val) ? val : 0;
            }
            return nums;
        }
    }
}
