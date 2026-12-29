using System;
using System.Collections.Generic;
using System.IO;
using System.Management;
using System.Text.RegularExpressions;
using System.Web.Script.Serialization;

namespace LuminaModelsInstaller
{
    public static class InstanceSniffer
    {
        private static readonly Regex FabricLibRegex = new Regex(
            @"fabric-loader[-:]([0-9]+\.[0-9]+(?:\.[0-9]+)?)",
            RegexOptions.IgnoreCase | RegexOptions.Compiled);

        private static readonly Regex McVerRegex = new Regex(
            @"(1\.[0-9]+(?:\.[0-9]+)?)",
            RegexOptions.Compiled);

        public static List<DetectedInstance> SniffAll(string savedPath)
        {
            var results = new List<DetectedInstance>();
            var seenDirs = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

            // 1. 优先嗅探当前正在运行的 Minecraft 进程（精准兼容 PCL2/HMCL/官方启动器/Prism 版本隔离）
            foreach (var inst in SniffRunningProcesses())
            {
                AddUnique(results, seenDirs, inst);
            }

            // 2. 已保存路径
            if (!string.IsNullOrWhiteSpace(savedPath) && Directory.Exists(savedPath))
            {
                var inst = InspectDirectory(savedPath, "已保存路径");
                if (inst != null) AddUnique(results, seenDirs, inst);
            }

            // 3. 常见启动器目录扫描
            foreach (string root in CandidateMinecraftRoots())
            {
                if (!Directory.Exists(root)) continue;
                string versionsDir = Path.Combine(root, "versions");
                if (Directory.Exists(versionsDir))
                {
                    try
                    {
                        foreach (string verDir in Directory.GetDirectories(versionsDir))
                        {
                            var inst = InspectDirectory(verDir, "自动扫描");
                            if (inst != null) AddUnique(results, seenDirs, inst);
                        }
                    }
                    catch { }
                }

                // 非版本隔离的根 .minecraft
                if (Directory.Exists(Path.Combine(root, "mods")))
                {
                    var inst = InspectDirectory(root, "默认 .minecraft");
                    if (inst != null) AddUnique(results, seenDirs, inst);
                }
            }

            return results;
        }

        public static DetectedInstance InspectDirectory(string selectedDir, string sourceHint)
        {
            if (string.IsNullOrWhiteSpace(selectedDir) || !Directory.Exists(selectedDir)) return null;
            string dir = Path.GetFullPath(selectedDir.TrimEnd('\\', '/'));

            // 如果用户直接选中了 mods 文件夹，自动回退到上一级游戏目录
            if (string.Equals(Path.GetFileName(dir), "mods", StringComparison.OrdinalIgnoreCase))
            {
                DirectoryInfo parent = Directory.GetParent(dir);
                if (parent != null) dir = parent.FullName;
            }

            var inst = new DetectedInstance
            {
                GameDir = dir,
                ModsDir = Path.Combine(dir, "mods"),
                VersionName = Path.GetFileName(dir),
                Loader = LoaderKind.Unknown,
                SourceHint = sourceHint
            };

            // 查找版本 JSON：优先 <dir>/<dirname>.json，其次目录下任意含 mainClass 的 .json
            string jsonPath = FindVersionJson(dir);
            if (!string.IsNullOrEmpty(jsonPath))
            {
                ParseVersionJson(jsonPath, inst);
            }
            else
            {
                // 如果用户选的是 .minecraft 根目录，尝试从 versions/ 中寻找 1.21.4 Fabric
                string versionsDir = Path.Combine(dir, "versions");
                if (Directory.Exists(versionsDir))
                {
                    DetectedInstance best = null;
                    try
                    {
                        foreach (string sub in Directory.GetDirectories(versionsDir))
                        {
                            string subJson = FindVersionJson(sub);
                            if (string.IsNullOrEmpty(subJson)) continue;
                            var probe = new DetectedInstance
                            {
                                GameDir = dir,
                                ModsDir = Path.Combine(dir, "mods"),
                                VersionName = Path.GetFileName(sub),
                                Loader = LoaderKind.Unknown,
                                SourceHint = sourceHint
                            };
                            ParseVersionJson(subJson, probe);
                            if (probe.Loader == LoaderKind.Fabric && probe.MinecraftVersion == "1.21.4")
                            {
                                best = probe;
                                break;
                            }
                            if (best == null && probe.Loader == LoaderKind.Fabric) best = probe;
                        }
                    }
                    catch { }
                    if (best != null) return best;
                }
            }

            // 若仍未识别，尝试从目录名推断
            if (string.IsNullOrEmpty(inst.MinecraftVersion))
            {
                var m = McVerRegex.Match(inst.VersionName ?? "");
                if (m.Success) inst.MinecraftVersion = m.Groups[1].Value;
            }
            if (inst.Loader == LoaderKind.Unknown && (inst.VersionName ?? "").IndexOf("fabric", StringComparison.OrdinalIgnoreCase) >= 0)
            {
                inst.Loader = LoaderKind.Fabric;
            }

            return inst;
        }

        private static List<DetectedInstance> SniffRunningProcesses()
        {
            var list = new List<DetectedInstance>();
            try
            {
                using (var searcher = new ManagementObjectSearcher(
                    "SELECT CommandLine FROM Win32_Process WHERE Name='javaw.exe' OR Name='java.exe'"))
                using (var objects = searcher.Get())
                {
                    foreach (ManagementBaseObject obj in objects)
                    {
                        string cmd = obj["CommandLine"] as string;
                        if (string.IsNullOrWhiteSpace(cmd)) continue;
                        if (cmd.IndexOf("--gameDir", StringComparison.OrdinalIgnoreCase) < 0) continue;

                        string gameDir = ExtractArg(cmd, "--gameDir");
                        string version = ExtractArg(cmd, "--version");
                        if (string.IsNullOrWhiteSpace(gameDir) || !Directory.Exists(gameDir)) continue;

                        var inst = InspectDirectory(gameDir, "正在运行的 Minecraft 进程");
                        if (inst == null) continue;
                        inst.IsRunningProcess = true;
                        if (!string.IsNullOrWhiteSpace(version)) inst.VersionName = version;

                        // 从命令行精确补全加载器类型与 Fabric 版本
                        var fm = FabricLibRegex.Match(cmd);
                        if (fm.Success)
                        {
                            inst.Loader = LoaderKind.Fabric;
                            inst.FabricLoaderVersion = fm.Groups[1].Value;
                        }
                        else if (cmd.IndexOf("net.fabricmc", StringComparison.OrdinalIgnoreCase) >= 0)
                        {
                            inst.Loader = LoaderKind.Fabric;
                        }
                        else if (cmd.IndexOf("neoforge", StringComparison.OrdinalIgnoreCase) >= 0
                            || cmd.IndexOf("minecraftforge", StringComparison.OrdinalIgnoreCase) >= 0
                            || cmd.IndexOf("quiltmc", StringComparison.OrdinalIgnoreCase) >= 0)
                        {
                            inst.Loader = LoaderKind.OtherModLoader;
                        }
                        else if (cmd.IndexOf("net.minecraft.client.main.Main", StringComparison.OrdinalIgnoreCase) >= 0)
                        {
                            inst.Loader = LoaderKind.Vanilla;
                        }

                        if (string.IsNullOrEmpty(inst.MinecraftVersion) && !string.IsNullOrEmpty(version))
                        {
                            var vm = McVerRegex.Match(version);
                            if (vm.Success) inst.MinecraftVersion = vm.Groups[1].Value;
                        }

                        list.Add(inst);
                    }
                }
            }
            catch
            {
                // WMI 不可用时静默降级为目录扫描
            }
            return list;
        }

        private static string ExtractArg(string cmd, string flag)
        {
            var m = Regex.Match(cmd, Regex.Escape(flag) + @"\s+(?:""([^""]+)""|(\S+))", RegexOptions.IgnoreCase);
            if (!m.Success) return null;
            return !string.IsNullOrEmpty(m.Groups[1].Value) ? m.Groups[1].Value : m.Groups[2].Value;
        }

        private static string FindVersionJson(string dir)
        {
            string name = Path.GetFileName(dir);
            string direct = Path.Combine(dir, name + ".json");
            if (File.Exists(direct)) return direct;

            try
            {
                foreach (string f in Directory.GetFiles(dir, "*.json"))
                {
                    string fn = Path.GetFileName(f);
                    if (fn.Equals("options.json", StringComparison.OrdinalIgnoreCase)) continue;
                    string head = File.ReadAllText(f);
                    if (head.IndexOf("\"mainClass\"", StringComparison.OrdinalIgnoreCase) >= 0
                        || head.IndexOf("\"patches\"", StringComparison.OrdinalIgnoreCase) >= 0)
                    {
                        return f;
                    }
                }
            }
            catch { }
            return null;
        }

        private static void ParseVersionJson(string jsonPath, DetectedInstance inst)
        {
            try
            {
                string raw = File.ReadAllText(jsonPath);
                var ser = new JavaScriptSerializer { MaxJsonLength = 32 * 1024 * 1024 };
                var dict = ser.Deserialize<Dictionary<string, object>>(raw);
                if (dict == null) return;

                string id = GetStr(dict, "id");
                string inheritsFrom = GetStr(dict, "inheritsFrom");
                string mainClass = GetStr(dict, "mainClass");

                if (!string.IsNullOrEmpty(id)) inst.VersionName = id;
                if (!string.IsNullOrEmpty(inheritsFrom))
                {
                    inst.MinecraftVersion = inheritsFrom;
                }
                else if (!string.IsNullOrEmpty(id))
                {
                    var m = McVerRegex.Match(id);
                    if (m.Success) inst.MinecraftVersion = m.Groups[1].Value;
                }

                // 兼容 HMCL / PCL2 patches 数组格式
                object patchesObj;
                if (dict.TryGetValue("patches", out patchesObj) && patchesObj is object[])
                {
                    object[] patches = (object[])patchesObj;
                    foreach (object pObj in patches)
                    {
                        var p = pObj as Dictionary<string, object>;
                        if (p == null) continue;
                        string pid = GetStr(p, "id");
                        string pver = GetStr(p, "version");
                        if (string.Equals(pid, "game", StringComparison.OrdinalIgnoreCase) && !string.IsNullOrEmpty(pver))
                        {
                            inst.MinecraftVersion = pver;
                        }
                        else if (string.Equals(pid, "fabric", StringComparison.OrdinalIgnoreCase))
                        {
                            inst.Loader = LoaderKind.Fabric;
                            if (!string.IsNullOrEmpty(pver)) inst.FabricLoaderVersion = pver;
                        }
                        else if (string.Equals(pid, "forge", StringComparison.OrdinalIgnoreCase)
                            || string.Equals(pid, "neoforge", StringComparison.OrdinalIgnoreCase)
                            || string.Equals(pid, "quilt", StringComparison.OrdinalIgnoreCase))
                        {
                            inst.Loader = LoaderKind.OtherModLoader;
                        }
                    }
                }

                // 常规 Fabric / Vanilla JSON 识别
                var fm = FabricLibRegex.Match(raw);
                if (fm.Success)
                {
                    inst.Loader = LoaderKind.Fabric;
                    if (string.IsNullOrEmpty(inst.FabricLoaderVersion))
                    {
                        inst.FabricLoaderVersion = fm.Groups[1].Value;
                    }
                }
                else if (inst.Loader == LoaderKind.Unknown)
                {
                    if (!string.IsNullOrEmpty(mainClass))
                    {
                        if (mainClass.IndexOf("fabricmc", StringComparison.OrdinalIgnoreCase) >= 0)
                            inst.Loader = LoaderKind.Fabric;
                        else if (mainClass.IndexOf("forge", StringComparison.OrdinalIgnoreCase) >= 0
                            || mainClass.IndexOf("quilt", StringComparison.OrdinalIgnoreCase) >= 0
                            || mainClass.IndexOf("cpw.mods", StringComparison.OrdinalIgnoreCase) >= 0)
                            inst.Loader = LoaderKind.OtherModLoader;
                        else if (mainClass.IndexOf("net.minecraft.client.main.Main", StringComparison.OrdinalIgnoreCase) >= 0)
                            inst.Loader = LoaderKind.Vanilla;
                    }
                }
            }
            catch { }
        }

        private static string GetStr(Dictionary<string, object> dict, string key)
        {
            object val;
            return dict.TryGetValue(key, out val) && val != null ? val.ToString() : null;
        }

        private static IEnumerable<string> CandidateMinecraftRoots()
        {
            var roots = new List<string>();
            string appData = Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData);
            if (!string.IsNullOrEmpty(appData))
            {
                roots.Add(Path.Combine(appData, ".minecraft"));
            }

            foreach (DriveInfo drive in DriveInfo.GetDrives())
            {
                if (drive.DriveType != DriveType.Fixed || !drive.IsReady) continue;
                string r = drive.RootDirectory.FullName;
                roots.Add(Path.Combine(r, ".minecraft"));
                roots.Add(Path.Combine(r, "MC", ".minecraft"));
                roots.Add(Path.Combine(r, "Minecraft", ".minecraft"));
                roots.Add(Path.Combine(r, "Games", ".minecraft"));
                roots.Add(Path.Combine(r, "C", ".minecraft"));
            }
            return roots;
        }

        private static void AddUnique(List<DetectedInstance> list, HashSet<string> seen, DetectedInstance inst)
        {
            if (inst == null || string.IsNullOrEmpty(inst.GameDir)) return;
            if (seen.Add(inst.GameDir))
            {
                list.Add(inst);
            }
        }
    }
}
