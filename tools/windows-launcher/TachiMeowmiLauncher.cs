using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.IO;
using System.IO.Compression;
using System.Net;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;
using System.Windows.Forms;

namespace TachiMeowmiLauncher
{
    static class Program
    {
        [DllImport("user32.dll")]
        private static extern bool SetProcessDPIAware();

        public const string SuwayomiVersion = "v2.4.2373";
        public const string SuwayomiZipUrl =
            "https://github.com/Suwayomi/Suwayomi-Server/releases/download/v2.4.2373/Suwayomi-Server-v2.4.2373-windows-x64.zip";
        public const string PythonEmbedUrl =
            "https://www.python.org/ftp/python/3.12.10/python-3.12.10-embed-amd64.zip";
        public const string KeiyoushiStoreUrl =
            "https://github.com/keiyoushi/extensions/raw/repo/index.pb";
        public const string PlaceholderClientId =
            "YOUR_DESKTOP_OAUTH_CLIENT_ID.apps.googleusercontent.com";
        public static readonly string[] BridgeFiles = new string[]
        {
            "tachimeowmi_sync_bridge.py",
            "sync_merger.py",
            "drive_client.py",
            "suwayomi_client.py"
        };

        [STAThread]
        static int Main(string[] args)
        {
            try
            {
                ServicePointManager.SecurityProtocol =
                    SecurityProtocolType.Tls12 | (SecurityProtocolType)12288;
            }
            catch { }

            try { SetProcessDPIAware(); } catch { }

            if (args != null && args.Length > 0 && string.Equals(args[0], "--self-test", StringComparison.OrdinalIgnoreCase))
            {
                return RunSelfTest();
            }

            try
            {
                BridgeHelper.ExtractBridgeResources();
            }
            catch (Exception ex)
            {
                MessageBox.Show(
                    "Could not prepare sync helper files:\n" + ex.Message,
                    "TachiMeowmi",
                    MessageBoxButtons.OK,
                    MessageBoxIcon.Error);
            }

            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            Application.Run(new MainForm());
            return 0;
        }

        private static int RunSelfTest()
        {
            List<string> extracted = BridgeHelper.ExtractBridgeResources();
            string stateDir = BridgeHelper.GetSyncStateDir();
            string suwayomiDir = BridgeHelper.GetSuwayomiDir();
            bool suwayomiInstalled = BridgeHelper.IsSuwayomiInstalled(suwayomiDir);
            string pythonExe = BridgeHelper.ResolvePythonExe();

            Dictionary<string, object> result = new Dictionary<string, object>();
            result["ok"] = (extracted.Count == BridgeFiles.Length);
            result["extractedCount"] = extracted.Count;
            result["bridgeDir"] = BridgeHelper.GetBridgeDir();
            result["extractedFiles"] = extracted;
            result["stateDir"] = stateDir;
            result["suwayomiDir"] = suwayomiDir;
            result["suwayomiInstalled"] = suwayomiInstalled;
            result["pythonExe"] = pythonExe ?? "";
            result["pythonFound"] = !string.IsNullOrEmpty(pythonExe);

            JavaScriptSerializer serializer = new JavaScriptSerializer();
            string json = serializer.Serialize(result);

            string reportDir = BridgeHelper.GetAppDir();
            Directory.CreateDirectory(reportDir);
            File.WriteAllText(Path.Combine(reportDir, "self-test.json"), json, new UTF8Encoding(false));

            try { Console.WriteLine(json); } catch { }
            return (extracted.Count == BridgeFiles.Length) ? 0 : 1;
        }
    }

    static class BridgeHelper
    {
        public static string GetAppDir()
        {
            string local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            return Path.Combine(local, "TachiMeowmi", "app");
        }

        public static string GetBridgeDir()
        {
            return Path.Combine(GetAppDir(), "bridge");
        }

        public static string GetPythonEmbedDir()
        {
            return Path.Combine(GetAppDir(), "python-embed");
        }

        public static string GetSyncStateDir()
        {
            string local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            return Path.Combine(local, "TachiMeowmi", "sync-bridge");
        }

        public static string GetConfigPath()
        {
            return Path.Combine(GetSyncStateDir(), "config.json");
        }

        public static string GetTokensPath()
        {
            return Path.Combine(GetSyncStateDir(), "tokens.json");
        }

        public static string GetSuwayomiDir()
        {
            if (Directory.Exists(@"D:\"))
            {
                return @"D:\DevTools\suwayomi";
            }
            string local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            return Path.Combine(local, "TachiMeowmi", "suwayomi");
        }

        public static string GetTempDir()
        {
            if (Directory.Exists(@"D:\DevTools\temp"))
            {
                return @"D:\DevTools\temp";
            }
            if (Directory.Exists(@"D:\"))
            {
                string dTemp = @"D:\DevTools\temp";
                Directory.CreateDirectory(dTemp);
                return dTemp;
            }
            return Path.GetTempPath();
        }

        public static bool IsSuwayomiInstalled(string suwayomiDir)
        {
            string jar = Path.Combine(suwayomiDir, "bin", "Suwayomi-Server.jar");
            string java = Path.Combine(suwayomiDir, "jre", "bin", "java.exe");
            return File.Exists(jar) && File.Exists(java);
        }

        public static List<string> ExtractBridgeResources()
        {
            string bridgeDir = GetBridgeDir();
            Directory.CreateDirectory(bridgeDir);
            Assembly asm = Assembly.GetExecutingAssembly();
            List<string> written = new List<string>();

            foreach (string fileName in Program.BridgeFiles)
            {
                using (Stream resStream = asm.GetManifestResourceStream(fileName))
                {
                    if (resStream == null)
                    {
                        throw new InvalidOperationException("Missing embedded resource: " + fileName);
                    }
                    byte[] payload;
                    using (MemoryStream ms = new MemoryStream())
                    {
                        resStream.CopyTo(ms);
                        payload = ms.ToArray();
                    }

                    string target = Path.Combine(bridgeDir, fileName);
                    bool needWrite = true;
                    if (File.Exists(target))
                    {
                        byte[] existing = File.ReadAllBytes(target);
                        if (existing.Length == payload.Length && ComputeSha256(existing) == ComputeSha256(payload))
                        {
                            needWrite = false;
                        }
                    }

                    if (needWrite)
                    {
                        File.WriteAllBytes(target, payload);
                    }
                    written.Add(fileName);
                }
            }
            return written;
        }

        private static string ComputeSha256(byte[] data)
        {
            using (SHA256 sha = SHA256.Create())
            {
                byte[] hash = sha.ComputeHash(data);
                StringBuilder sb = new StringBuilder(hash.Length * 2);
                for (int i = 0; i < hash.Length; i++)
                {
                    sb.Append(hash[i].ToString("x2"));
                }
                return sb.ToString();
            }
        }

        public static string ResolvePythonExe()
        {
            string pathEnv = Environment.GetEnvironmentVariable("PATH") ?? "";
            string[] dirs = pathEnv.Split(new char[] { ';' }, StringSplitOptions.RemoveEmptyEntries);
            foreach (string dir in dirs)
            {
                try
                {
                    string candidate = Path.Combine(dir.Trim(), "python.exe");
                    if (File.Exists(candidate) && IsPython312OrNewer(candidate))
                    {
                        return candidate;
                    }
                }
                catch { }
            }

            string embedExe = Path.Combine(GetPythonEmbedDir(), "python.exe");
            if (File.Exists(embedExe) && IsPython312OrNewer(embedExe))
            {
                return embedExe;
            }

            return null;
        }

        private static bool IsPython312OrNewer(string exePath)
        {
            try
            {
                ProcessStartInfo psi = new ProcessStartInfo();
                psi.FileName = exePath;
                psi.Arguments = "-c \"import sys; print(sys.version_info[0]*100+sys.version_info[1])\"";
                psi.UseShellExecute = false;
                psi.CreateNoWindow = true;
                psi.RedirectStandardOutput = true;
                psi.RedirectStandardError = true;
                using (Process p = Process.Start(psi))
                {
                    string output = p.StandardOutput.ReadToEnd().Trim();
                    if (!p.WaitForExit(5000))
                    {
                        try { p.Kill(); } catch { }
                        return false;
                    }
                    int encoded;
                    if (p.ExitCode == 0 && int.TryParse(output, out encoded))
                    {
                        return encoded >= 312;
                    }
                }
            }
            catch { }
            return false;
        }

        public static Dictionary<string, object> LoadConfig()
        {
            Dictionary<string, object> cfg = new Dictionary<string, object>();
            cfg["googleClientId"] = "";
            cfg["googleClientSecret"] = "";
            cfg["suwayomiUrl"] = "http://127.0.0.1:4567";
            cfg["suwayomiAuthMode"] = "NONE";
            cfg["suwayomiUsername"] = "";
            cfg["suwayomiPassword"] = "";
            cfg["syncIntervalMinutes"] = 15;

            string path = GetConfigPath();
            if (!File.Exists(path))
            {
                return cfg;
            }
            try
            {
                string raw = File.ReadAllText(path, Encoding.UTF8);
                JavaScriptSerializer js = new JavaScriptSerializer();
                Dictionary<string, object> loaded = js.Deserialize<Dictionary<string, object>>(raw);
                if (loaded != null)
                {
                    foreach (KeyValuePair<string, object> kv in loaded)
                    {
                        cfg[kv.Key] = kv.Value;
                    }
                }
            }
            catch { }
            return cfg;
        }

        public static void SaveConfig(string clientId, string clientSecret)
        {
            string dir = GetSyncStateDir();
            Directory.CreateDirectory(dir);
            Dictionary<string, object> cfg = LoadConfig();
            cfg["googleClientId"] = (clientId ?? "").Trim();
            cfg["googleClientSecret"] = (clientSecret ?? "").Trim();
            if (!cfg.ContainsKey("suwayomiUrl") || string.IsNullOrWhiteSpace(Convert.ToString(cfg["suwayomiUrl"])))
            {
                cfg["suwayomiUrl"] = "http://127.0.0.1:4567";
            }
            if (!cfg.ContainsKey("suwayomiAuthMode"))
            {
                cfg["suwayomiAuthMode"] = "NONE";
            }
            if (!cfg.ContainsKey("syncIntervalMinutes"))
            {
                cfg["syncIntervalMinutes"] = 15;
            }

            JavaScriptSerializer js = new JavaScriptSerializer();
            string json = js.Serialize(cfg);
            File.WriteAllText(GetConfigPath(), json, new UTF8Encoding(false));
        }

        public static bool HasValidClientId(Dictionary<string, object> cfg)
        {
            if (!cfg.ContainsKey("googleClientId") || cfg["googleClientId"] == null)
            {
                return false;
            }
            string id = Convert.ToString(cfg["googleClientId"]).Trim();
            return id.Length > 0 && !string.Equals(id, Program.PlaceholderClientId, StringComparison.OrdinalIgnoreCase);
        }

        public static bool TestSuwayomiGraphQL(string baseUrl)
        {
            try
            {
                string url = baseUrl.TrimEnd('/') + "/api/graphql";
                HttpWebRequest req = (HttpWebRequest)WebRequest.Create(url);
                req.Method = "POST";
                req.ContentType = "application/json";
                req.Timeout = 2500;
                req.ReadWriteTimeout = 2500;
                byte[] body = Encoding.UTF8.GetBytes("{\"query\":\"{ __typename }\"}");
                req.ContentLength = body.Length;
                using (Stream reqStream = req.GetRequestStream())
                {
                    reqStream.Write(body, 0, body.Length);
                }
                using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
                {
                    if (resp.StatusCode != HttpStatusCode.OK) return false;
                    using (StreamReader sr = new StreamReader(resp.GetResponseStream(), Encoding.UTF8))
                    {
                        string text = sr.ReadToEnd();
                        return text.IndexOf("__typename", StringComparison.Ordinal) >= 0 ||
                               text.IndexOf("\"Query\"", StringComparison.Ordinal) >= 0;
                    }
                }
            }
            catch
            {
                return false;
            }
        }

        public static void DownloadFileWithProgress(string url, string destPath, Action<int, string> onProgress)
        {
            HttpWebRequest req = (HttpWebRequest)WebRequest.Create(url);
            req.UserAgent = "TachiMeowmi-Windows-Launcher/1.0";
            req.AllowAutoRedirect = true;
            req.Timeout = 60000;
            req.ReadWriteTimeout = 60000;

            using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
            {
                long total = resp.ContentLength;
                byte[] buffer = new byte[65536];
                long readTotal = 0;
                int lastPct = -1;

                using (Stream input = resp.GetResponseStream())
                using (FileStream output = new FileStream(destPath, FileMode.Create, FileAccess.Write, FileShare.None))
                {
                    int read;
                    while ((read = input.Read(buffer, 0, buffer.Length)) > 0)
                    {
                        output.Write(buffer, 0, read);
                        readTotal += read;
                        if (total > 0)
                        {
                            int pct = (int)Math.Min(100, (readTotal * 100L) / total);
                            if (pct != lastPct)
                            {
                                lastPct = pct;
                                double mbDone = readTotal / 1048576.0;
                                double mbTotal = total / 1048576.0;
                                onProgress(pct, string.Format("{0:0.0} / {1:0.0} MB", mbDone, mbTotal));
                            }
                        }
                    }
                }
            }
        }

        public static void ExtractZipFlatten(string zipPath, string targetDir)
        {
            string tempExtract = Path.Combine(GetTempDir(), "tachimeowmi-extract-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(tempExtract);
            try
            {
                ZipFile.ExtractToDirectory(zipPath, tempExtract);
                string parent = Path.GetDirectoryName(targetDir);
                if (!string.IsNullOrEmpty(parent) && !Directory.Exists(parent))
                {
                    Directory.CreateDirectory(parent);
                }
                if (Directory.Exists(targetDir))
                {
                    Directory.Delete(targetDir, true);
                }

                string[] topEntries = Directory.GetFileSystemEntries(tempExtract);
                if (topEntries.Length == 1 && Directory.Exists(topEntries[0]))
                {
                    Directory.Move(topEntries[0], targetDir);
                }
                else
                {
                    Directory.Move(tempExtract, targetDir);
                    tempExtract = null;
                }
            }
            finally
            {
                if (!string.IsNullOrEmpty(tempExtract) && Directory.Exists(tempExtract))
                {
                    try { Directory.Delete(tempExtract, true); } catch { }
                }
            }
        }

        public static void OpenReaderWindow(string url)
        {
            string[] candidates = new string[]
            {
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFilesX86), @"Microsoft\Edge\Application\msedge.exe"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), @"Microsoft\Edge\Application\msedge.exe"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), @"Google\Chrome\Application\chrome.exe"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFilesX86), @"Google\Chrome\Application\chrome.exe")
            };

            foreach (string exe in candidates)
            {
                if (File.Exists(exe))
                {
                    ProcessStartInfo psi = new ProcessStartInfo();
                    psi.FileName = exe;
                    psi.Arguments = "--app=" + url;
                    psi.UseShellExecute = true;
                    Process.Start(psi);
                    return;
                }
            }

            ProcessStartInfo fallback = new ProcessStartInfo();
            fallback.FileName = url;
            fallback.UseShellExecute = true;
            Process.Start(fallback);
        }
    }

    class CardPanel : Panel
    {
        public Color FillColor = Color.FromArgb(27, 31, 39);
        public Color BorderColor = Color.FromArgb(44, 50, 62);
        public int CornerRadius = 14;

        public CardPanel()
        {
            DoubleBuffered = true;
            BackColor = Color.FromArgb(17, 19, 24);
        }

        protected override void OnPaint(PaintEventArgs e)
        {
            e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
            Rectangle rect = new Rectangle(0, 0, Width - 1, Height - 1);
            using (GraphicsPath path = CreateRoundRect(rect, CornerRadius))
            using (SolidBrush fill = new SolidBrush(FillColor))
            using (Pen border = new Pen(BorderColor, 1f))
            {
                e.Graphics.FillPath(fill, path);
                e.Graphics.DrawPath(border, path);
            }
            base.OnPaint(e);
        }

        public static GraphicsPath CreateRoundRect(Rectangle rect, int radius)
        {
            GraphicsPath path = new GraphicsPath();
            int d = radius * 2;
            path.AddArc(rect.X, rect.Y, d, d, 180, 90);
            path.AddArc(rect.Right - d, rect.Y, d, d, 270, 90);
            path.AddArc(rect.Right - d, rect.Bottom - d, d, d, 0, 90);
            path.AddArc(rect.X, rect.Bottom - d, d, d, 90, 90);
            path.CloseFigure();
            return path;
        }
    }

    class MainForm : Form
    {
        private readonly Color BgCanvas = Color.FromArgb(17, 19, 24);
        private readonly Color BgCard = Color.FromArgb(27, 31, 39);
        private readonly Color BgInput = Color.FromArgb(20, 23, 30);
        private readonly Color BorderSubtle = Color.FromArgb(44, 50, 62);
        private readonly Color TextPrimary = Color.FromArgb(244, 241, 234);
        private readonly Color TextMuted = Color.FromArgb(164, 171, 184);
        private readonly Color AccentGold = Color.FromArgb(224, 164, 88);
        private readonly Color AccentGoldDark = Color.FromArgb(26, 20, 12);
        private readonly Color StatusOk = Color.FromArgb(95, 194, 132);
        private readonly Color StatusWarn = Color.FromArgb(224, 164, 88);
        private readonly Color StatusErr = Color.FromArgb(232, 118, 112);

        private Label lblStatusPill;
        private Label lblReaderDetail;
        private ProgressBar progressBar;
        private Button btnOpenReader;
        private Button btnCopyStore;

        private CardPanel cardSync;
        private Label lblSyncStatus;
        private Panel panelCredSaved;
        private Label lblCredSaved;
        private Button btnEditCreds;
        private Panel panelCredEdit;
        private TextBox txtClientId;
        private TextBox txtClientSecret;
        private Button btnSaveCreds;
        private Button btnSignIn;
        private Button btnSyncNow;
        private CheckBox chkAutoSync;

        private Button btnMinimizeTray;
        private NotifyIcon trayIcon;
        private System.Windows.Forms.Timer autoSyncTimer;

        private Process suwayomiProcess;
        private bool isBusy;
        private bool credsEditExpanded;
        private string suwayomiDir;

        public MainForm()
        {
            suwayomiDir = BridgeHelper.GetSuwayomiDir();
            InitializeUi();
            InitializeTray();
            RefreshUiState();
        }

        private void InitializeUi()
        {
            Text = "TachiMeowmi";
            StartPosition = FormStartPosition.CenterScreen;
            FormBorderStyle = FormBorderStyle.FixedSingle;
            MaximizeBox = false;
            ClientSize = new Size(520, 632);
            BackColor = BgCanvas;
            ForeColor = TextPrimary;
            Font = new Font("Segoe UI", 9.5f, FontStyle.Regular);

            try
            {
                Icon appIcon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
                if (appIcon != null)
                {
                    Icon = appIcon;
                }
            }
            catch { }

            // Header
            PictureBox picLogo = new PictureBox();
            picLogo.Bounds = new Rectangle(24, 22, 46, 46);
            picLogo.SizeMode = PictureBoxSizeMode.Zoom;
            picLogo.BackColor = BgCanvas;
            try
            {
                if (Icon != null)
                {
                    picLogo.Image = Icon.ToBitmap();
                }
            }
            catch { }
            Controls.Add(picLogo);

            Label lblTitle = new Label();
            lblTitle.Text = "TachiMeowmi";
            lblTitle.Font = new Font("Segoe UI", 17f, FontStyle.Bold);
            lblTitle.ForeColor = TextPrimary;
            lblTitle.AutoSize = true;
            lblTitle.Location = new Point(80, 18);
            Controls.Add(lblTitle);

            Label lblSubtitle = new Label();
            lblSubtitle.Text = "Desktop Reader & Google Drive Sync";
            lblSubtitle.Font = new Font("Segoe UI", 9f, FontStyle.Regular);
            lblSubtitle.ForeColor = TextMuted;
            lblSubtitle.AutoSize = true;
            lblSubtitle.Location = new Point(82, 48);
            Controls.Add(lblSubtitle);

            lblStatusPill = new Label();
            lblStatusPill.Text = "Ready";
            lblStatusPill.Font = new Font("Segoe UI", 8.5f, FontStyle.Bold);
            lblStatusPill.ForeColor = AccentGold;
            lblStatusPill.BackColor = Color.FromArgb(46, 38, 25);
            lblStatusPill.TextAlign = ContentAlignment.MiddleCenter;
            lblStatusPill.Bounds = new Rectangle(372, 28, 124, 28);
            Controls.Add(lblStatusPill);

            // Card 1: Manga Reader
            CardPanel cardReader = new CardPanel();
            cardReader.Bounds = new Rectangle(24, 88, 472, 186);
            cardReader.FillColor = BgCard;
            cardReader.BorderColor = BorderSubtle;
            Controls.Add(cardReader);

            Label lblReaderHeading = new Label();
            lblReaderHeading.Text = "MANGA READER";
            lblReaderHeading.Font = new Font("Segoe UI", 8.2f, FontStyle.Bold);
            lblReaderHeading.ForeColor = AccentGold;
            lblReaderHeading.AutoSize = true;
            lblReaderHeading.Location = new Point(20, 16);
            cardReader.Controls.Add(lblReaderHeading);

            lblReaderDetail = new Label();
            lblReaderDetail.Text = "Opens your desktop manga library powered by Suwayomi-Server.";
            lblReaderDetail.Font = new Font("Segoe UI", 9f, FontStyle.Regular);
            lblReaderDetail.ForeColor = TextMuted;
            lblReaderDetail.Bounds = new Rectangle(20, 38, 432, 34);
            cardReader.Controls.Add(lblReaderDetail);

            btnOpenReader = new Button();
            btnOpenReader.Text = "Open Manga Reader";
            btnOpenReader.Font = new Font("Segoe UI", 10.5f, FontStyle.Bold);
            btnOpenReader.FlatStyle = FlatStyle.Flat;
            btnOpenReader.FlatAppearance.BorderSize = 0;
            btnOpenReader.BackColor = AccentGold;
            btnOpenReader.ForeColor = AccentGoldDark;
            btnOpenReader.Cursor = Cursors.Hand;
            btnOpenReader.Bounds = new Rectangle(20, 78, 432, 46);
            btnOpenReader.Click += OnOpenReaderClick;
            cardReader.Controls.Add(btnOpenReader);

            btnCopyStore = CreateSecondaryButton("Copy Extension Store URL", new Rectangle(20, 134, 432, 34));
            btnCopyStore.Click += OnCopyStoreClick;
            cardReader.Controls.Add(btnCopyStore);

            progressBar = new ProgressBar();
            progressBar.Bounds = new Rectangle(24, 282, 472, 8);
            progressBar.Visible = false;
            Controls.Add(progressBar);

            // Card 2: Google Drive Cloud Sync
            cardSync = new CardPanel();
            cardSync.Bounds = new Rectangle(24, 298, 472, 272);
            cardSync.FillColor = BgCard;
            cardSync.BorderColor = BorderSubtle;
            Controls.Add(cardSync);

            Label lblSyncHeading = new Label();
            lblSyncHeading.Text = "GOOGLE DRIVE CLOUD SYNC (OPTIONAL)";
            lblSyncHeading.Font = new Font("Segoe UI", 8.2f, FontStyle.Bold);
            lblSyncHeading.ForeColor = AccentGold;
            lblSyncHeading.AutoSize = true;
            lblSyncHeading.Location = new Point(20, 16);
            cardSync.Controls.Add(lblSyncHeading);

            lblSyncStatus = new Label();
            lblSyncStatus.Text = "Not signed in. Sync keeps this PC and your phone matched.";
            lblSyncStatus.Font = new Font("Segoe UI", 9f, FontStyle.Regular);
            lblSyncStatus.ForeColor = TextMuted;
            lblSyncStatus.Bounds = new Rectangle(20, 38, 432, 36);
            cardSync.Controls.Add(lblSyncStatus);

            // Collapsed saved credentials row
            panelCredSaved = new Panel();
            panelCredSaved.BackColor = BgInput;
            panelCredSaved.Bounds = new Rectangle(20, 78, 432, 38);
            cardSync.Controls.Add(panelCredSaved);

            lblCredSaved = new Label();
            lblCredSaved.Text = "Google Desktop credentials saved locally";
            lblCredSaved.ForeColor = StatusOk;
            lblCredSaved.Font = new Font("Segoe UI", 9f, FontStyle.Regular);
            lblCredSaved.AutoSize = true;
            lblCredSaved.Location = new Point(12, 10);
            panelCredSaved.Controls.Add(lblCredSaved);

            btnEditCreds = CreateSecondaryButton("Edit", new Rectangle(356, 5, 66, 28));
            btnEditCreds.Click += delegate
            {
                credsEditExpanded = true;
                LayoutSyncCard();
            };
            panelCredSaved.Controls.Add(btnEditCreds);

            // Expanded credentials panel
            panelCredEdit = new Panel();
            panelCredEdit.BackColor = BgInput;
            panelCredEdit.Bounds = new Rectangle(20, 78, 432, 114);
            cardSync.Controls.Add(panelCredEdit);

            Label lblCid = new Label();
            lblCid.Text = "Desktop Client ID";
            lblCid.ForeColor = TextMuted;
            lblCid.Font = new Font("Segoe UI", 8.2f, FontStyle.Regular);
            lblCid.AutoSize = true;
            lblCid.Location = new Point(10, 8);
            panelCredEdit.Controls.Add(lblCid);

            txtClientId = new TextBox();
            txtClientId.BackColor = BgCard;
            txtClientId.ForeColor = TextPrimary;
            txtClientId.BorderStyle = BorderStyle.FixedSingle;
            txtClientId.Bounds = new Rectangle(10, 26, 412, 24);
            panelCredEdit.Controls.Add(txtClientId);

            Label lblCsec = new Label();
            lblCsec.Text = "Desktop Client Secret (saved privately in %LOCALAPPDATA%)";
            lblCsec.ForeColor = TextMuted;
            lblCsec.Font = new Font("Segoe UI", 8.2f, FontStyle.Regular);
            lblCsec.AutoSize = true;
            lblCsec.Location = new Point(10, 56);
            panelCredEdit.Controls.Add(lblCsec);

            txtClientSecret = new TextBox();
            txtClientSecret.BackColor = BgCard;
            txtClientSecret.ForeColor = TextPrimary;
            txtClientSecret.BorderStyle = BorderStyle.FixedSingle;
            txtClientSecret.UseSystemPasswordChar = true;
            txtClientSecret.Bounds = new Rectangle(10, 74, 318, 24);
            panelCredEdit.Controls.Add(txtClientSecret);

            btnSaveCreds = CreateSecondaryButton("Save", new Rectangle(338, 72, 84, 28));
            btnSaveCreds.Click += OnSaveCredsClick;
            panelCredEdit.Controls.Add(btnSaveCreds);

            btnSignIn = CreateSecondaryButton("Sign in with Google", new Rectangle(20, 202, 210, 38));
            btnSignIn.Click += OnSignInClick;
            cardSync.Controls.Add(btnSignIn);

            btnSyncNow = CreateSecondaryButton("Sync Now", new Rectangle(242, 202, 210, 38));
            btnSyncNow.Click += OnSyncNowClick;
            cardSync.Controls.Add(btnSyncNow);

            chkAutoSync = new CheckBox();
            chkAutoSync.Text = "Auto-sync every 15 minutes while open";
            chkAutoSync.ForeColor = TextMuted;
            chkAutoSync.Checked = true;
            chkAutoSync.AutoSize = true;
            chkAutoSync.Location = new Point(22, 246);
            chkAutoSync.CheckedChanged += OnAutoSyncToggle;
            cardSync.Controls.Add(chkAutoSync);

            // Footer
            btnMinimizeTray = CreateSecondaryButton("Minimize to Tray", new Rectangle(24, 584, 152, 32));
            btnMinimizeTray.Click += delegate { MinimizeToTray(); };
            Controls.Add(btnMinimizeTray);

            Label lblFooter = new Label();
            lblFooter.Text = "v1.0.0  |  Suwayomi " + Program.SuwayomiVersion;
            lblFooter.ForeColor = TextMuted;
            lblFooter.Font = new Font("Segoe UI", 8.2f, FontStyle.Regular);
            lblFooter.TextAlign = ContentAlignment.MiddleRight;
            lblFooter.Bounds = new Rectangle(260, 588, 236, 24);
            Controls.Add(lblFooter);

            autoSyncTimer = new System.Windows.Forms.Timer();
            autoSyncTimer.Interval = 15 * 60 * 1000;
            autoSyncTimer.Tick += OnAutoSyncTick;
            autoSyncTimer.Start();

            FormClosing += OnFormClosingHandler;
        }

        private Button CreateSecondaryButton(string text, Rectangle bounds)
        {
            Button btn = new Button();
            btn.Text = text;
            btn.Font = new Font("Segoe UI", 9f, FontStyle.Bold);
            btn.FlatStyle = FlatStyle.Flat;
            btn.FlatAppearance.BorderSize = 1;
            btn.FlatAppearance.BorderColor = BorderSubtle;
            btn.BackColor = Color.FromArgb(36, 41, 51);
            btn.ForeColor = TextPrimary;
            btn.Cursor = Cursors.Hand;
            btn.Bounds = bounds;
            return btn;
        }

        private void InitializeTray()
        {
            ContextMenuStrip menu = new ContextMenuStrip();
            menu.Items.Add("Open Reader", null, delegate { OnOpenReaderClick(this, EventArgs.Empty); });
            menu.Items.Add("Sync Now", null, delegate { OnSyncNowClick(this, EventArgs.Empty); });
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add("Show Window", null, delegate { RestoreFromTray(); });
            menu.Items.Add("Quit", null, delegate { Close(); });

            trayIcon = new NotifyIcon();
            trayIcon.Text = "TachiMeowmi";
            trayIcon.Icon = Icon;
            trayIcon.ContextMenuStrip = menu;
            trayIcon.Visible = false;
            trayIcon.DoubleClick += delegate { RestoreFromTray(); };
        }

        private void MinimizeToTray()
        {
            Hide();
            trayIcon.Visible = true;
        }

        private void RestoreFromTray()
        {
            trayIcon.Visible = false;
            Show();
            WindowState = FormWindowState.Normal;
            Activate();
        }

        private void RefreshUiState()
        {
            Dictionary<string, object> cfg = BridgeHelper.LoadConfig();
            bool hasClientId = BridgeHelper.HasValidClientId(cfg);
            bool hasTokens = File.Exists(BridgeHelper.GetTokensPath());

            if (hasClientId && string.IsNullOrEmpty(txtClientId.Text))
            {
                txtClientId.Text = Convert.ToString(cfg["googleClientId"]);
            }
            if (cfg.ContainsKey("googleClientSecret") && string.IsNullOrEmpty(txtClientSecret.Text))
            {
                txtClientSecret.Text = Convert.ToString(cfg["googleClientSecret"]);
            }

            if (!hasClientId)
            {
                credsEditExpanded = true;
            }
            LayoutSyncCard();

            if (BridgeHelper.IsSuwayomiInstalled(suwayomiDir))
            {
                lblReaderDetail.Text = "Installed at " + suwayomiDir + ". Click below to launch.";
            }
            else
            {
                lblReaderDetail.Text = "First run will automatically download the reader (~328 MB) once.";
            }

            if (hasTokens)
            {
                lblSyncStatus.Text = "Connected to Google Drive. Click Sync Now anytime.";
                lblSyncStatus.ForeColor = StatusOk;
                btnSignIn.Text = "Reconnect Google";
            }
            else if (hasClientId)
            {
                lblSyncStatus.Text = "Credentials saved. Click Sign in with Google to connect Drive.";
                lblSyncStatus.ForeColor = TextMuted;
                btnSignIn.Text = "Sign in with Google";
            }
            else
            {
                lblSyncStatus.Text = "Optional: paste your Google Desktop Client ID & Secret below.";
                lblSyncStatus.ForeColor = TextMuted;
                btnSignIn.Text = "Sign in with Google";
            }
        }

        private void LayoutSyncCard()
        {
            if (credsEditExpanded)
            {
                panelCredSaved.Visible = false;
                panelCredEdit.Visible = true;
                btnSignIn.Top = 202;
                btnSyncNow.Top = 202;
                chkAutoSync.Top = 246;
                cardSync.Height = 276;
            }
            else
            {
                panelCredSaved.Visible = true;
                panelCredEdit.Visible = false;
                btnSignIn.Top = 128;
                btnSyncNow.Top = 128;
                chkAutoSync.Top = 176;
                cardSync.Height = 208;
            }
            cardSync.Invalidate();
        }

        private void SetStatus(string text, Color foreColor)
        {
            if (InvokeRequired)
            {
                BeginInvoke(new Action<string, Color>(SetStatus), text, foreColor);
                return;
            }
            lblStatusPill.Text = text;
            lblStatusPill.ForeColor = foreColor;
        }

        private void SetBusy(bool busy, bool showProgress)
        {
            if (InvokeRequired)
            {
                BeginInvoke(new Action<bool, bool>(SetBusy), busy, showProgress);
                return;
            }
            isBusy = busy;
            btnOpenReader.Enabled = !busy;
            btnSignIn.Enabled = !busy;
            btnSyncNow.Enabled = !busy;
            btnSaveCreds.Enabled = !busy;
            progressBar.Visible = showProgress;
            if (!showProgress)
            {
                progressBar.Value = 0;
            }
        }

        private void SetProgress(int value, string detail)
        {
            if (InvokeRequired)
            {
                BeginInvoke(new Action<int, string>(SetProgress), value, detail);
                return;
            }
            progressBar.Style = ProgressBarStyle.Continuous;
            progressBar.Value = Math.Max(0, Math.Min(100, value));
            lblReaderDetail.Text = detail;
        }

        private void OnCopyStoreClick(object sender, EventArgs e)
        {
            try
            {
                Clipboard.SetText(Program.KeiyoushiStoreUrl);
                string orig = btnCopyStore.Text;
                btnCopyStore.Text = "Copied! Paste in Suwayomi Settings -> Browse";
                System.Windows.Forms.Timer reset = new System.Windows.Forms.Timer();
                reset.Interval = 2200;
                reset.Tick += delegate
                {
                    reset.Stop();
                    reset.Dispose();
                    btnCopyStore.Text = orig;
                };
                reset.Start();
            }
            catch (Exception ex)
            {
                MessageBox.Show("Could not copy URL: " + ex.Message, "TachiMeowmi");
            }
        }

        private void OnSaveCredsClick(object sender, EventArgs e)
        {
            string cid = txtClientId.Text.Trim();
            string csec = txtClientSecret.Text.Trim();
            if (string.IsNullOrEmpty(cid))
            {
                MessageBox.Show("Please enter your Google Desktop Client ID.", "TachiMeowmi",
                    MessageBoxButtons.OK, MessageBoxIcon.Warning);
                return;
            }
            BridgeHelper.SaveConfig(cid, csec);
            credsEditExpanded = false;
            LayoutSyncCard();
            lblSyncStatus.Text = "Credentials saved privately. Click Sign in with Google.";
            lblSyncStatus.ForeColor = StatusOk;
            SetStatus("Ready", AccentGold);
        }

        private void OnOpenReaderClick(object sender, EventArgs e)
        {
            if (isBusy) return;
            SetBusy(true, false);
            SetStatus("Starting...", StatusWarn);

            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    string baseUrl = GetSuwayomiBaseUrl();

                    if (!BridgeHelper.IsSuwayomiInstalled(suwayomiDir))
                    {
                        SetStatus("Downloading...", StatusWarn);
                        BeginInvoke(new Action(delegate
                        {
                            progressBar.Visible = true;
                            lblReaderDetail.Text = "Downloading Suwayomi-Server " + Program.SuwayomiVersion + "...";
                        }));

                        string zipPath = Path.Combine(BridgeHelper.GetTempDir(), "suwayomi-win-launcher.zip");
                        BridgeHelper.DownloadFileWithProgress(Program.SuwayomiZipUrl, zipPath,
                            delegate(int pct, string text)
                            {
                                SetProgress(pct, "Downloading reader... " + text);
                            });

                        BeginInvoke(new Action(delegate
                        {
                            progressBar.Style = ProgressBarStyle.Marquee;
                            lblReaderDetail.Text = "Extracting reader to " + suwayomiDir + "...";
                        }));

                        BridgeHelper.ExtractZipFlatten(zipPath, suwayomiDir);
                        try { File.Delete(zipPath); } catch { }
                    }

                    if (!BridgeHelper.TestSuwayomiGraphQL(baseUrl))
                    {
                        SetStatus("Starting Reader", StatusWarn);
                        BeginInvoke(new Action(delegate
                        {
                            lblReaderDetail.Text = "Starting background manga engine...";
                            progressBar.Visible = true;
                            progressBar.Style = ProgressBarStyle.Marquee;
                        }));

                        StartSuwayomiHeadless();

                        bool ready = false;
                        for (int i = 0; i < 45; i++)
                        {
                            Thread.Sleep(1000);
                            if (BridgeHelper.TestSuwayomiGraphQL(baseUrl))
                            {
                                ready = true;
                                break;
                            }
                            if (suwayomiProcess != null && suwayomiProcess.HasExited)
                            {
                                break;
                            }
                        }

                        if (!ready)
                        {
                            throw new InvalidOperationException(
                                "The manga reader took too long to start on " + baseUrl + ". Please try again.");
                        }
                    }

                    BridgeHelper.OpenReaderWindow(baseUrl);
                    SetStatus("Reader Running", StatusOk);
                    BeginInvoke(new Action(delegate
                    {
                        lblReaderDetail.Text = "Running at " + baseUrl + " (keep this window or tray open).";
                    }));
                }
                catch (Exception ex)
                {
                    SetStatus("Error", StatusErr);
                    BeginInvoke(new Action(delegate
                    {
                        lblReaderDetail.Text = ex.Message;
                        MessageBox.Show(ex.Message, "TachiMeowmi", MessageBoxButtons.OK, MessageBoxIcon.Error);
                    }));
                }
                finally
                {
                    SetBusy(false, false);
                }
            });
        }

        private void StartSuwayomiHeadless()
        {
            string javaExe = Path.Combine(suwayomiDir, "jre", "bin", "java.exe");
            string serverJar = Path.Combine(suwayomiDir, "bin", "Suwayomi-Server.jar");
            string dataDir = Path.Combine(suwayomiDir, "data");
            Directory.CreateDirectory(dataDir);

            ProcessStartInfo psi = new ProcessStartInfo();
            psi.FileName = javaExe;
            psi.Arguments =
                "-Dsuwayomi.tachidesk.config.server.rootDir=\"" + dataDir + "\" " +
                "-Dsuwayomi.tachidesk.config.server.initialOpenInBrowserEnabled=false " +
                "-jar \"" + serverJar + "\"";
            psi.WorkingDirectory = suwayomiDir;
            psi.UseShellExecute = false;
            psi.CreateNoWindow = true;

            suwayomiProcess = Process.Start(psi);
        }

        private string GetSuwayomiBaseUrl()
        {
            Dictionary<string, object> cfg = BridgeHelper.LoadConfig();
            string url = cfg.ContainsKey("suwayomiUrl") ? Convert.ToString(cfg["suwayomiUrl"]) : "";
            return string.IsNullOrWhiteSpace(url) ? "http://127.0.0.1:4567" : url.Trim().TrimEnd('/');
        }

        private void OnSignInClick(object sender, EventArgs e)
        {
            if (isBusy) return;
            Dictionary<string, object> cfg = BridgeHelper.LoadConfig();
            if (!BridgeHelper.HasValidClientId(cfg))
            {
                credsEditExpanded = true;
                LayoutSyncCard();
                MessageBox.Show(
                    "Paste your Google Desktop Client ID and click Save first.",
                    "TachiMeowmi",
                    MessageBoxButtons.OK,
                    MessageBoxIcon.Information);
                return;
            }

            RunBridgeCommandAsync("login", "Signing in...", "Sign-in window opened in your browser.");
        }

        private void OnSyncNowClick(object sender, EventArgs e)
        {
            if (isBusy) return;
            if (!File.Exists(BridgeHelper.GetTokensPath()))
            {
                MessageBox.Show(
                    "Please click Sign in with Google first.",
                    "TachiMeowmi",
                    MessageBoxButtons.OK,
                    MessageBoxIcon.Information);
                return;
            }
            RunBridgeCommandAsync("sync", "Syncing...", "Syncing library with Google Drive...");
        }

        private void OnAutoSyncToggle(object sender, EventArgs e)
        {
            autoSyncTimer.Enabled = chkAutoSync.Checked;
        }

        private void OnAutoSyncTick(object sender, EventArgs e)
        {
            if (isBusy || !chkAutoSync.Checked) return;
            if (!File.Exists(BridgeHelper.GetTokensPath())) return;
            if (!BridgeHelper.TestSuwayomiGraphQL(GetSuwayomiBaseUrl())) return;
            RunBridgeCommandAsync("sync", "Auto-Syncing...", "Running scheduled 15-minute sync...");
        }

        private void RunBridgeCommandAsync(string command, string pillText, string statusText)
        {
            SetBusy(true, true);
            SetStatus(pillText, StatusWarn);
            BeginInvoke(new Action(delegate
            {
                progressBar.Style = ProgressBarStyle.Marquee;
                lblSyncStatus.Text = statusText;
                lblSyncStatus.ForeColor = TextMuted;
            }));

            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    BridgeHelper.ExtractBridgeResources();
                    string pythonExe = EnsurePythonEmbeddedOrSystem();
                    string entry = Path.Combine(BridgeHelper.GetBridgeDir(), "tachimeowmi_sync_bridge.py");

                    ProcessStartInfo psi = new ProcessStartInfo();
                    psi.FileName = pythonExe;
                    psi.Arguments = "\"" + entry + "\" " + command;
                    psi.WorkingDirectory = BridgeHelper.GetBridgeDir();
                    psi.UseShellExecute = false;
                    psi.CreateNoWindow = true;
                    psi.RedirectStandardOutput = true;
                    psi.RedirectStandardError = true;

                    StringBuilder stdout = new StringBuilder();
                    StringBuilder stderr = new StringBuilder();
                    using (Process p = new Process())
                    {
                        p.StartInfo = psi;
                        p.OutputDataReceived += delegate(object s, DataReceivedEventArgs ev)
                        {
                            if (ev.Data != null) stdout.AppendLine(ev.Data);
                        };
                        p.ErrorDataReceived += delegate(object s, DataReceivedEventArgs ev)
                        {
                            if (ev.Data != null) stderr.AppendLine(ev.Data);
                        };
                        p.Start();
                        p.BeginOutputReadLine();
                        p.BeginErrorReadLine();

                        int timeoutMs = (command == "login") ? 180000 : 120000;
                        if (!p.WaitForExit(timeoutMs))
                        {
                            try { p.Kill(); } catch { }
                            throw new TimeoutException("The operation timed out. Please try again.");
                        }
                        p.WaitForExit();

                        string summary = PickLastMeaningfulLine(stdout.ToString());
                        string errText = PickLastMeaningfulLine(stderr.ToString());
                        if (p.ExitCode != 0)
                        {
                            string msg = !string.IsNullOrEmpty(errText) ? errText :
                                         (!string.IsNullOrEmpty(summary) ? summary : "Sync command failed.");
                            throw new InvalidOperationException(msg);
                        }

                        string timeText = DateTime.Now.ToString("HH:mm");
                        string okMsg = !string.IsNullOrEmpty(summary) ? summary : "Completed at " + timeText;
                        SetStatus(command == "login" ? "Connected" : "Synced", StatusOk);
                        BeginInvoke(new Action(delegate
                        {
                            lblSyncStatus.Text = okMsg + " (" + timeText + ")";
                            lblSyncStatus.ForeColor = StatusOk;
                            btnSignIn.Text = "Reconnect Google";
                        }));
                    }
                }
                catch (Exception ex)
                {
                    SetStatus("Error", StatusErr);
                    BeginInvoke(new Action(delegate
                    {
                        lblSyncStatus.Text = ex.Message;
                        lblSyncStatus.ForeColor = StatusErr;
                    }));
                }
                finally
                {
                    SetBusy(false, false);
                }
            });
        }

        private string EnsurePythonEmbeddedOrSystem()
        {
            string existing = BridgeHelper.ResolvePythonExe();
            if (!string.IsNullOrEmpty(existing))
            {
                return existing;
            }

            SetStatus("Setting up...", StatusWarn);
            BeginInvoke(new Action(delegate
            {
                lblSyncStatus.Text = "Downloading portable Python helper (~11 MB, one-time)...";
                progressBar.Style = ProgressBarStyle.Continuous;
            }));

            string zipPath = Path.Combine(BridgeHelper.GetTempDir(), "tachimeowmi-py-embed.zip");
            BridgeHelper.DownloadFileWithProgress(Program.PythonEmbedUrl, zipPath,
                delegate(int pct, string text)
                {
                    SetProgress(pct, "Downloading sync helper... " + text);
                });

            string embedDir = BridgeHelper.GetPythonEmbedDir();
            BridgeHelper.ExtractZipFlatten(zipPath, embedDir);
            try { File.Delete(zipPath); } catch { }

            string embedExe = Path.Combine(embedDir, "python.exe");
            if (!File.Exists(embedExe))
            {
                throw new InvalidOperationException("Portable Python setup did not complete cleanly.");
            }
            return embedExe;
        }

        private static string PickLastMeaningfulLine(string text)
        {
            if (string.IsNullOrWhiteSpace(text)) return "";
            string[] lines = text.Split(new char[] { '\r', '\n' }, StringSplitOptions.RemoveEmptyEntries);
            for (int i = lines.Length - 1; i >= 0; i--)
            {
                string trimmed = lines[i].Trim();
                if (trimmed.Length > 0)
                {
                    return trimmed.Length > 150 ? trimmed.Substring(0, 150) + "..." : trimmed;
                }
            }
            return "";
        }

        private void OnFormClosingHandler(object sender, FormClosingEventArgs e)
        {
            if (trayIcon != null)
            {
                trayIcon.Visible = false;
                trayIcon.Dispose();
                trayIcon = null;
            }
            if (autoSyncTimer != null)
            {
                autoSyncTimer.Stop();
                autoSyncTimer.Dispose();
            }
            if (suwayomiProcess != null && !suwayomiProcess.HasExited)
            {
                try
                {
                    suwayomiProcess.Kill();
                }
                catch { }
            }
        }
    }
}
