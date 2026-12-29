using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace LuminaModelsInstaller
{
    public class MainForm : Form
    {
        private ComboBox cmbInstances;
        private Button btnSniff;
        private Button btnBrowse;
        private Label lblInstanceStatus;
        private Label lblManifestInfo;
        private ListView lvMods;
        private Button btnRefresh;
        private Button btnSync;
        private ProgressBar progressBar;
        private TextBox txtLog;

        private SavedInstallerConfig savedConfig;
        private RemoteManifest remoteManifest;
        private List<DetectedInstance> detectedInstances = new List<DetectedInstance>();
        private DetectedInstance currentInstance;
        private List<ModCompareRow> currentRows = new List<ModCompareRow>();
        private bool isBusy;

        public MainForm()
        {
            Text = "LuminaModels 一键环境同步工具 v2.0";
            ClientSize = new Size(760, 620);
            MinimumSize = new Size(680, 560);
            StartPosition = FormStartPosition.CenterScreen;
            Font = new Font("Microsoft YaHei UI", 9.5F, FontStyle.Regular);
            BackColor = Color.FromArgb(248, 250, 252);

            BuildUi();
            Load += async (s, e) => await InitializeAsync();
        }

        private void BuildUi()
        {
            // 顶部标题栏
            var header = new Panel
            {
                Dock = DockStyle.Top,
                Height = 76,
                BackColor = Color.FromArgb(24, 34, 52),
                Padding = new Padding(18, 12, 18, 10)
            };
            var lblTitle = new Label
            {
                Text = "LuminaModels 客户端环境一键安装 / 同步工具",
                ForeColor = Color.White,
                Font = new Font("Microsoft YaHei UI", 13.5F, FontStyle.Bold),
                AutoSize = true,
                Location = new Point(18, 12)
            };
            var lblSub = new Label
            {
                Text = "自动嗅探你的 Minecraft 1.21.4 Fabric 游戏目录，实时连接服务器检查并同步必需 Mod 与更新",
                ForeColor = Color.FromArgb(186, 205, 228),
                Font = new Font("Microsoft YaHei UI", 9F),
                AutoSize = true,
                Location = new Point(20, 44)
            };
            header.Controls.Add(lblTitle);
            header.Controls.Add(lblSub);
            Controls.Add(header);

            var mainPanel = new Panel
            {
                Dock = DockStyle.Fill,
                Padding = new Padding(16, 12, 16, 12)
            };
            Controls.Add(mainPanel);
            mainPanel.BringToFront();

            // 区块 1：游戏目录与路径嗅探
            var grpPath = new GroupBox
            {
                Text = "第一步：选择或自动嗅探 Minecraft 1.21.4 Fabric 游戏目录",
                Location = new Point(16, 10),
                Size = new Size(728, 122),
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right
            };

            var lblGuide = new Label
            {
                Text = "提示：保持游戏运行中点击「重新嗅探」识别最准确；也支持直接选择 PCL2/HMCL 的版本目录或 .minecraft 目录。",
                ForeColor = Color.FromArgb(80, 92, 108),
                Font = new Font("Microsoft YaHei UI", 8.5F),
                Location = new Point(12, 22),
                Size = new Size(700, 20),
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right
            };

            cmbInstances = new ComboBox
            {
                DropDownStyle = ComboBoxStyle.DropDownList,
                Location = new Point(12, 46),
                Size = new Size(498, 28),
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right
            };
            cmbInstances.SelectedIndexChanged += (s, e) => OnInstanceSelected();

            btnSniff = new Button
            {
                Text = "重新嗅探",
                Location = new Point(518, 45),
                Size = new Size(92, 29),
                Anchor = AnchorStyles.Top | AnchorStyles.Right
            };
            btnSniff.Click += async (s, e) => await RunSniffAsync();

            btnBrowse = new Button
            {
                Text = "手动选择...",
                Location = new Point(618, 45),
                Size = new Size(96, 29),
                Anchor = AnchorStyles.Top | AnchorStyles.Right
            };
            btnBrowse.Click += (s, e) => BrowseFolder();

            lblInstanceStatus = new Label
            {
                Text = "正在检测游戏实例...",
                Location = new Point(12, 82),
                Size = new Size(702, 32),
                ForeColor = Color.FromArgb(55, 65, 81),
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right
            };

            grpPath.Controls.Add(lblGuide);
            grpPath.Controls.Add(cmbInstances);
            grpPath.Controls.Add(btnSniff);
            grpPath.Controls.Add(btnBrowse);
            grpPath.Controls.Add(lblInstanceStatus);
            mainPanel.Controls.Add(grpPath);

            // 区块 2：服务器 Mod 清单
            var grpMods = new GroupBox
            {
                Text = "第二步：服务器实时 Mod 清单比对（必选自动勾选，可选按需勾选）",
                Location = new Point(16, 140),
                Size = new Size(728, 232),
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right | AnchorStyles.Bottom
            };

            lblManifestInfo = new Label
            {
                Text = "正在从服务器获取最新清单...",
                ForeColor = Color.FromArgb(71, 85, 105),
                Font = new Font("Microsoft YaHei UI", 8.5F),
                Location = new Point(12, 22),
                Size = new Size(580, 20),
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right
            };

            btnRefresh = new Button
            {
                Text = "刷新清单",
                Location = new Point(622, 18),
                Size = new Size(92, 26),
                Anchor = AnchorStyles.Top | AnchorStyles.Right
            };
            btnRefresh.Click += async (s, e) => await RefreshManifestAsync();

            lvMods = new ListView
            {
                View = View.Details,
                CheckBoxes = true,
                FullRowSelect = true,
                GridLines = true,
                Location = new Point(12, 48),
                Size = new Size(702, 172),
                Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right | AnchorStyles.Bottom
            };
            lvMods.Columns.Add("Mod 名称", 290);
            lvMods.Columns.Add("类型", 65);
            lvMods.Columns.Add("状态", 125);
            lvMods.Columns.Add("目标文件", 200);
            lvMods.ItemCheck += (s, e) =>
            {
                if (e.Index >= 0 && e.Index < currentRows.Count)
                {
                    var r = currentRows[e.Index];
                    if (r.State == ModSyncState.LocalNewer)
                    {
                        e.NewValue = CheckState.Unchecked;
                    }
                    else if (r.IsRequired && (r.State == ModSyncState.Missing || r.State == ModSyncState.NeedsUpdate))
                    {
                        e.NewValue = CheckState.Checked;
                    }
                }
            };

            grpMods.Controls.Add(lblManifestInfo);
            grpMods.Controls.Add(btnRefresh);
            grpMods.Controls.Add(lvMods);
            mainPanel.Controls.Add(grpMods);

            // 区块 3：操作与日志
            btnSync = new Button
            {
                Text = "一键安装 / 同步已勾选的 Mod",
                Location = new Point(16, 382),
                Size = new Size(250, 38),
                BackColor = Color.FromArgb(22, 163, 74),
                ForeColor = Color.White,
                FlatStyle = FlatStyle.Flat,
                Font = new Font("Microsoft YaHei UI", 10F, FontStyle.Bold),
                Anchor = AnchorStyles.Bottom | AnchorStyles.Left
            };
            btnSync.FlatAppearance.BorderSize = 0;
            btnSync.Click += async (s, e) => await RunSyncAsync();

            progressBar = new ProgressBar
            {
                Location = new Point(278, 389),
                Size = new Size(466, 24),
                Anchor = AnchorStyles.Bottom | AnchorStyles.Left | AnchorStyles.Right
            };

            txtLog = new TextBox
            {
                Multiline = true,
                ReadOnly = true,
                ScrollBars = ScrollBars.Vertical,
                BackColor = Color.White,
                Font = new Font("Consolas", 9F),
                Location = new Point(16, 428),
                Size = new Size(728, 102),
                Anchor = AnchorStyles.Bottom | AnchorStyles.Left | AnchorStyles.Right
            };

            mainPanel.Controls.Add(btnSync);
            mainPanel.Controls.Add(progressBar);
            mainPanel.Controls.Add(txtLog);
        }

        private async Task InitializeAsync()
        {
            savedConfig = ModSyncService.LoadConfig();
            Log("已启动 LuminaModels 同步工具，正在连接服务器清单...");
            await RefreshManifestAsync();
            await RunSniffAsync();
        }

        private async Task RefreshManifestAsync()
        {
            SetBusy(true);
            try
            {
                remoteManifest = await ModSyncService.FetchManifestAsync(savedConfig.manifestUrl);
                lblManifestInfo.Text = string.Format(
                    "服务器要求：Minecraft {0} + Fabric >= {1} | 必选 {2} 项，可选 {3} 项",
                    remoteManifest.minecraftVersion,
                    remoteManifest.minFabricLoader,
                    remoteManifest.requiredMods.Count,
                    remoteManifest.optionalMods.Count);
                Log("✔ 已获取服务器最新清单 (版本: " + (remoteManifest.version ?? "latest") + ")");
                RefreshModComparison();
            }
            catch (Exception ex)
            {
                lblManifestInfo.Text = "获取服务器清单失败：" + ex.Message;
                Log("✘ 获取服务器清单失败：" + ex.Message);
            }
            finally
            {
                SetBusy(false);
            }
        }

        private async Task RunSniffAsync()
        {
            SetBusy(true);
            try
            {
                string savedPath = savedConfig != null ? savedConfig.savedInstancePath : null;
                detectedInstances = await Task.Run(() => InstanceSniffer.SniffAll(savedPath));

                cmbInstances.Items.Clear();
                foreach (var inst in detectedInstances)
                {
                    cmbInstances.Items.Add(inst);
                }

                if (detectedInstances.Count == 0)
                {
                    currentInstance = null;
                    lblInstanceStatus.ForeColor = Color.FromArgb(185, 28, 28);
                    lblInstanceStatus.Text = "✘ 未自动嗅探到游戏目录。请先启动一次 MC 1.21.4 Fabric 再点「重新嗅探」，或点「手动选择...」指定版本目录。";
                    Log("未自动找到 Minecraft 实例目录，等待用户手动选择。");
                    RefreshModComparison();
                    return;
                }

                // 自动选中最匹配的 1.21.4 Fabric 实例
                int bestIndex = 0;
                string reqMc = remoteManifest != null ? remoteManifest.minecraftVersion : "1.21.4";
                string minFl = remoteManifest != null ? remoteManifest.minFabricLoader : "0.16.0";
                for (int i = 0; i < detectedInstances.Count; i++)
                {
                    if (detectedInstances[i].MatchesRequirement(reqMc, minFl))
                    {
                        bestIndex = i;
                        break;
                    }
                }
                cmbInstances.SelectedIndex = bestIndex;
            }
            finally
            {
                SetBusy(false);
            }
        }

        private void BrowseFolder()
        {
            using (var dlg = new FolderBrowserDialog())
            {
                dlg.Description = "请选择你的 MC 1.21.4 Fabric 版本目录（例如 .minecraft\\versions\\1.21.4-Fabric 0.16.14 或 .minecraft）";
                if (currentInstance != null && Directory.Exists(currentInstance.GameDir))
                {
                    dlg.SelectedPath = currentInstance.GameDir;
                }
                if (dlg.ShowDialog(this) != DialogResult.OK) return;

                var inst = InstanceSniffer.InspectDirectory(dlg.SelectedPath, "手动选择");
                if (inst == null) return;

                detectedInstances.Insert(0, inst);
                cmbInstances.Items.Insert(0, inst);
                cmbInstances.SelectedIndex = 0;
            }
        }

        private void OnInstanceSelected()
        {
            if (cmbInstances.SelectedIndex < 0 || cmbInstances.SelectedIndex >= detectedInstances.Count)
            {
                currentInstance = null;
                return;
            }

            currentInstance = detectedInstances[cmbInstances.SelectedIndex];
            string reqMc = remoteManifest != null ? remoteManifest.minecraftVersion : "1.21.4";
            string minFl = remoteManifest != null ? remoteManifest.minFabricLoader : "0.16.0";

            if (currentInstance.MatchesRequirement(reqMc, minFl))
            {
                lblInstanceStatus.ForeColor = Color.FromArgb(21, 128, 61);
                lblInstanceStatus.Text = string.Format(
                    "✔ 已识别符合要求的实例：{0}（MC {1} / Fabric {2}），已自动记住该路径。",
                    currentInstance.VersionName,
                    currentInstance.MinecraftVersion ?? reqMc,
                    currentInstance.FabricLoaderVersion ?? "未知");

                savedConfig.savedInstancePath = currentInstance.GameDir;
                savedConfig.savedVersionName = currentInstance.VersionName;
                ModSyncService.SaveConfig(savedConfig);
                Log("✔ 已识别并保存 1.21.4 Fabric 路径：" + currentInstance.GameDir);
            }
            else if (currentInstance.Loader == LoaderKind.Vanilla)
            {
                lblInstanceStatus.ForeColor = Color.FromArgb(180, 83, 9);
                lblInstanceStatus.Text = string.Format(
                    "⚠ 检测到原版客户端（{0}）：原版无法加载 Mod。请先在启动器安装 MC {1} + Fabric >= {2}，再点击「重新嗅探」。",
                    currentInstance.VersionName, reqMc, minFl);
                Log("⚠ 当前选中目录为原版客户端：" + currentInstance.GameDir);
            }
            else if (currentInstance.Loader == LoaderKind.OtherModLoader)
            {
                lblInstanceStatus.ForeColor = Color.FromArgb(185, 28, 28);
                lblInstanceStatus.Text = "✘ 检测到非 Fabric 模组端（Forge/NeoForge/Quilt），本服仅支持 MC " + reqMc + " Fabric。";
            }
            else if (currentInstance.Loader == LoaderKind.Fabric)
            {
                lblInstanceStatus.ForeColor = Color.FromArgb(180, 83, 9);
                lblInstanceStatus.Text = string.Format(
                    "⚠ 检测到 Fabric 实例（MC {0} / Fabric {1}），与服务器要求（MC {2} / Fabric >= {3}）不完全匹配。",
                    currentInstance.MinecraftVersion ?? "?",
                    currentInstance.FabricLoaderVersion ?? "?",
                    reqMc, minFl);
            }
            else
            {
                lblInstanceStatus.ForeColor = Color.FromArgb(180, 83, 9);
                lblInstanceStatus.Text = "⚠ 未能从该目录识别出 Fabric 版本信息，若确认这就是 1.21.4 Fabric 目录也可直接同步到其 mods 文件夹。";
            }

            RefreshModComparison();
        }

        private void RefreshModComparison()
        {
            lvMods.Items.Clear();
            currentRows.Clear();
            if (remoteManifest == null) return;

            string modsDir = currentInstance != null ? currentInstance.ModsDir : null;
            currentRows = ModSyncService.Compare(remoteManifest, modsDir);

            foreach (var row in currentRows)
            {
                string stateText;
                Color stateColor;
                bool defaultChecked;
                switch (row.State)
                {
                    case ModSyncState.UpToDate:
                        stateText = "✔ 已是最新";
                        stateColor = Color.FromArgb(21, 128, 61);
                        defaultChecked = row.IsRequired;
                        break;
                    case ModSyncState.LocalNewer:
                        stateText = "✔ 本地版本更新 (跳过)";
                        stateColor = Color.FromArgb(21, 128, 61);
                        defaultChecked = false;
                        break;
                    case ModSyncState.DifferentBuildSameVersion:
                        stateText = "⚠ 同版本不同构建 (保留本地)";
                        stateColor = Color.FromArgb(180, 83, 9);
                        defaultChecked = false;
                        break;
                    case ModSyncState.NeedsUpdate:
                        stateText = "⬆ 有新版本 (待更新)";
                        stateColor = Color.FromArgb(180, 83, 9);
                        defaultChecked = true;
                        break;
                    default:
                        stateText = "⬇ 未安装";
                        stateColor = Color.FromArgb(29, 78, 216);
                        defaultChecked = row.IsRequired;
                        break;
                }

                var lvi = new ListViewItem(row.Remote.name ?? row.Remote.id)
                {
                    Checked = defaultChecked
                };
                lvi.SubItems.Add(row.IsRequired ? "必选" : "可选");
                var subState = lvi.SubItems.Add(stateText);
                subState.ForeColor = stateColor;
                lvi.SubItems.Add(row.Remote.file ?? "");
                lvi.UseItemStyleForSubItems = false;
                lvMods.Items.Add(lvi);
            }
        }

        private async Task RunSyncAsync()
        {
            if (isBusy) return;
            if (remoteManifest == null)
            {
                MessageBox.Show(this, "尚未获取到服务器清单，请先点击「刷新清单」。", "提示", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                return;
            }
            if (currentInstance == null)
            {
                MessageBox.Show(this, "请先嗅探或手动选择你的 MC 1.21.4 Fabric 游戏目录。", "提示", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                return;
            }

            if (currentInstance.Loader == LoaderKind.Vanilla)
            {
                MessageBox.Show(this,
                    "当前选中的是原版客户端，直接放入 Mod 不会生效。\n\n请先在你的启动器（如 PCL2 / HMCL / 官方启动器）中安装 Minecraft "
                    + remoteManifest.minecraftVersion + " + Fabric (>= " + remoteManifest.minFabricLoader
                    + ")，然后重新打开或点击「重新嗅探」。",
                    "检测到原版客户端", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                return;
            }

            var toSync = new List<ModCompareRow>();
            for (int i = 0; i < currentRows.Count && i < lvMods.Items.Count; i++)
            {
                if (!lvMods.Items[i].Checked) continue;
                var st = currentRows[i].State;
                if (st == ModSyncState.Missing || st == ModSyncState.NeedsUpdate || st == ModSyncState.DifferentBuildSameVersion)
                {
                    toSync.Add(currentRows[i]);
                }
            }

            if (toSync.Count == 0)
            {
                MessageBox.Show(this, "所有已勾选的 Mod 均已是最新版本，无需下载！", "已是最新", MessageBoxButtons.OK, MessageBoxIcon.Information);
                return;
            }

            SetBusy(true);
            progressBar.Minimum = 0;
            progressBar.Maximum = toSync.Count;
            progressBar.Value = 0;

            int okCount = 0;
            try
            {
                foreach (var row in toSync)
                {
                    await ModSyncService.SyncModAsync(row, currentInstance.ModsDir, msg =>
                        BeginInvoke((Action)(() => Log(msg))));
                    okCount++;
                    progressBar.Value = okCount;
                }

                RefreshModComparison();
                Log("🎉 全部 " + okCount + " 项 Mod 同步完成！目标目录：" + currentInstance.ModsDir);
                MessageBox.Show(this,
                    "已成功安装/更新 " + okCount + " 项 Mod！\n\n目标目录：" + currentInstance.ModsDir
                    + "\n\n如果 Minecraft 当前正在运行，请重启游戏使新 Mod 生效。",
                    "同步完成", MessageBoxButtons.OK, MessageBoxIcon.Information);
            }
            catch (Exception ex)
            {
                Log("✘ 同步中止：" + ex.Message);
                MessageBox.Show(this, "同步过程中出现问题：\n" + ex.Message, "同步失败", MessageBoxButtons.OK, MessageBoxIcon.Error);
            }
            finally
            {
                SetBusy(false);
            }
        }

        private void SetBusy(bool busy)
        {
            isBusy = busy;
            btnSniff.Enabled = !busy;
            btnBrowse.Enabled = !busy;
            btnRefresh.Enabled = !busy;
            btnSync.Enabled = !busy;
            cmbInstances.Enabled = !busy;
        }

        private void Log(string msg)
        {
            txtLog.AppendText("[" + DateTime.Now.ToString("HH:mm:ss") + "] " + msg + Environment.NewLine);
        }
    }
}
