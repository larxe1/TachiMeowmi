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

        public const string AppVersion = "2.0.0";
        public const string SuwayomiVersion = "v2.4.2373";
        public const string SuwayomiUrl = "http://127.0.0.1:4567";
        public const string SyncApiBase = "http://127.0.0.1:4568";
        public const string SyncApiPrefix = "http://127.0.0.1:4568/";
        public const string WebUiZipResource = "desktop-webui.zip";
        public const string SingleInstanceMutexName = "Local\\TachiMeowmiDesktopLauncher";
        public const string SuwayomiZipUrl =
            "https://github.com/Suwayomi/Suwayomi-Server/releases/download/v2.4.2373/Suwayomi-Server-v2.4.2373-windows-x64.zip";
        public const string PythonEmbedUrl =
            "https://www.python.org/ftp/python/3.12.10/python-3.12.10-embed-amd64.zip";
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

            if (args != null && args.Length > 0 &&
                string.Equals(args[0], "--self-test", StringComparison.OrdinalIgnoreCase))
            {
                return RunSelfTest();
            }

            bool createdNew;
            using (Mutex singleInstanceMutex = new Mutex(true, SingleInstanceMutexName, out createdNew))
            {
                if (!createdNew)
                {
                    try
                    {
                        BridgeHelper.OpenReaderWindow(BridgeHelper.GetSuwayomiBaseUrl());
                    }
                    catch { }
                    return 0;
                }

                Application.EnableVisualStyles();
                Application.SetCompatibleTextRenderingDefault(false);
                Application.Run(new LauncherAppContext());
                GC.KeepAlive(singleInstanceMutex);
            }
            return 0;
        }

        private static int RunSelfTest()
        {
            List<string> extracted = new List<string>();
            bool webUiExtracted = false;
            string errorMessage = "";
            string suwayomiDir = BridgeHelper.GetSuwayomiDir();
            string webUiDir = BridgeHelper.GetWebUiDir(suwayomiDir);

            try
            {
                BridgeHelper.EnsureDefaultCredentialsInConfig();
                extracted = BridgeHelper.ExtractBridgeResources();
                webUiExtracted = BridgeHelper.ExtractWebUiResource(suwayomiDir);
            }
            catch (Exception ex)
            {
                errorMessage = ex.Message;
            }

            bool suwayomiInstalled = BridgeHelper.IsSuwayomiInstalled(suwayomiDir);
            string pythonExe = BridgeHelper.ResolvePythonExe();
            bool ok = (extracted.Count == BridgeFiles.Length) && webUiExtracted && string.IsNullOrEmpty(errorMessage);

            Dictionary<string, object> result = new Dictionary<string, object>();
            result["ok"] = ok;
            result["extractedBridgeCount"] = extracted.Count;
            result["extractedFiles"] = extracted;
            result["bridgeDir"] = BridgeHelper.GetBridgeDir();
            result["webUiExtracted"] = webUiExtracted;
            result["webUiDir"] = webUiDir;
            result["stateDir"] = BridgeHelper.GetSyncStateDir();
            result["suwayomiDir"] = suwayomiDir;
            result["suwayomiInstalled"] = suwayomiInstalled;
            result["builtInOAuthEmbedded"] = !string.IsNullOrEmpty(BuiltInOAuthConfig.DesktopClientId);
            result["pythonExe"] = pythonExe ?? "";
            result["pythonFound"] = !string.IsNullOrEmpty(pythonExe);
            if (!string.IsNullOrEmpty(errorMessage))
            {
                result["error"] = errorMessage;
            }

            JavaScriptSerializer serializer = new JavaScriptSerializer();
            string json = serializer.Serialize(result);

            string reportDir = BridgeHelper.GetAppDir();
            Directory.CreateDirectory(reportDir);
            File.WriteAllText(Path.Combine(reportDir, "self-test.json"), json, new UTF8Encoding(false));

            try { Console.WriteLine(json); } catch { }
            return ok ? 0 : 1;
        }
    }

    static class BridgeHelper
    {
        private const string WebUiStampFileName = ".meowmi-webui.sha256";
        private static readonly string[] RequiredWebUiFiles = new string[]
        {
            "index.html",
            "styles.css",
            Path.Combine("js", "app.js")
        };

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

        public static string GetLauncherStatePath()
        {
            return Path.Combine(GetSyncStateDir(), "launcher-state.json");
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

        public static string GetWebUiDir(string suwayomiDir)
        {
            return Path.Combine(suwayomiDir, "data", "webUI");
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

        public static string GetSuwayomiBaseUrl()
        {
            Dictionary<string, object> cfg = LoadConfig();
            string url = cfg.ContainsKey("suwayomiUrl") ? Convert.ToString(cfg["suwayomiUrl"]) : "";
            return string.IsNullOrWhiteSpace(url) ? Program.SuwayomiUrl : url.Trim().TrimEnd('/');
        }

        public static bool IsSuwayomiInstalled(string suwayomiDir)
        {
            string jar = Path.Combine(suwayomiDir, "bin", "Suwayomi-Server.jar");
            string java = Path.Combine(suwayomiDir, "jre", "bin", "java.exe");
            return File.Exists(jar) && File.Exists(java);
        }

        public static string GenerateSessionToken()
        {
            byte[] bytes = new byte[16];
            using (RNGCryptoServiceProvider rng = new RNGCryptoServiceProvider())
            {
                rng.GetBytes(bytes);
            }
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < bytes.Length; i++)
            {
                sb.Append(bytes[i].ToString("x2"));
            }
            return sb.ToString();
        }

        public static bool FixedTimeEquals(string a, string b)
        {
            if (a == null || b == null) return false;
            byte[] ba = Encoding.UTF8.GetBytes(a);
            byte[] bb = Encoding.UTF8.GetBytes(b);
            if (ba.Length != bb.Length) return false;
            int diff = 0;
            for (int i = 0; i < ba.Length; i++)
            {
                diff |= ba[i] ^ bb[i];
            }
            return diff == 0;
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
                    byte[] payload = ReadAllBytes(resStream);
                    string target = Path.Combine(bridgeDir, fileName);
                    WriteBytesIfChanged(target, payload);
                    written.Add(fileName);
                }
            }
            return written;
        }

        public static bool ExtractWebUiResource(string suwayomiDir)
        {
            Assembly asm = Assembly.GetExecutingAssembly();
            byte[] zipBytes;
            using (Stream resStream = asm.GetManifestResourceStream(Program.WebUiZipResource))
            {
                if (resStream == null)
                {
                    throw new InvalidOperationException("Missing embedded resource: " + Program.WebUiZipResource);
                }
                zipBytes = ReadAllBytes(resStream);
            }

            string webUiDir = GetWebUiDir(suwayomiDir);
            Directory.CreateDirectory(webUiDir);

            string newHash = ComputeSha256(zipBytes);
            string stampPath = Path.Combine(webUiDir, WebUiStampFileName);
            bool alreadyCurrent = false;
            if (File.Exists(stampPath) && VerifyRequiredWebUiFiles(webUiDir))
            {
                try
                {
                    string existingHash = File.ReadAllText(stampPath, Encoding.UTF8).Trim();
                    if (string.Equals(existingHash, newHash, StringComparison.OrdinalIgnoreCase))
                    {
                        alreadyCurrent = true;
                    }
                }
                catch { }
            }

            if (!alreadyCurrent)
            {
                string fullBase = Path.GetFullPath(webUiDir).TrimEnd(Path.DirectorySeparatorChar) +
                    Path.DirectorySeparatorChar;
                HashSet<string> expectedFiles = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

                using (MemoryStream ms = new MemoryStream(zipBytes))
                using (ZipArchive archive = new ZipArchive(ms, ZipArchiveMode.Read))
                {
                    foreach (ZipArchiveEntry entry in archive.Entries)
                    {
                        if (string.IsNullOrEmpty(entry.FullName)) continue;
                        if (entry.FullName.EndsWith("/") || entry.FullName.EndsWith("\\")) continue;

                        string relPath = entry.FullName
                            .Replace('/', Path.DirectorySeparatorChar)
                            .TrimStart(Path.DirectorySeparatorChar);
                        if (string.IsNullOrEmpty(relPath)) continue;

                        string destPath = Path.GetFullPath(Path.Combine(webUiDir, relPath));
                        if (!destPath.StartsWith(fullBase, StringComparison.OrdinalIgnoreCase))
                        {
                            throw new InvalidDataException("Unsafe zip entry path: " + entry.FullName);
                        }

                        string parentDir = Path.GetDirectoryName(destPath);
                        if (!string.IsNullOrEmpty(parentDir) && !Directory.Exists(parentDir))
                        {
                            Directory.CreateDirectory(parentDir);
                        }

                        byte[] entryBytes;
                        using (Stream entryStream = entry.Open())
                        {
                            entryBytes = ReadAllBytes(entryStream);
                        }
                        WriteBytesIfChanged(destPath, entryBytes);
                        expectedFiles.Add(destPath);
                    }
                }

                // Preserve sync-config.json and stamp file; remove obsolete files from prior builds.
                expectedFiles.Add(Path.GetFullPath(Path.Combine(webUiDir, "sync-config.json")));
                expectedFiles.Add(Path.GetFullPath(stampPath));
                RemoveStaleWebUiFiles(webUiDir, expectedFiles);

                File.WriteAllText(stampPath, newHash, new UTF8Encoding(false));
            }

            return VerifyRequiredWebUiFiles(webUiDir);
        }

        private static bool VerifyRequiredWebUiFiles(string webUiDir)
        {
            for (int i = 0; i < RequiredWebUiFiles.Length; i++)
            {
                if (!File.Exists(Path.Combine(webUiDir, RequiredWebUiFiles[i])))
                {
                    return false;
                }
            }
            return true;
        }

        private static void RemoveStaleWebUiFiles(string webUiDir, HashSet<string> expectedFiles)
        {
            try
            {
                string[] files = Directory.GetFiles(webUiDir, "*", SearchOption.AllDirectories);
                for (int i = 0; i < files.Length; i++)
                {
                    string full = Path.GetFullPath(files[i]);
                    if (!expectedFiles.Contains(full))
                    {
                        try { File.Delete(full); } catch { }
                    }
                }

                string[] dirs = Directory.GetDirectories(webUiDir, "*", SearchOption.AllDirectories);
                Array.Sort(dirs, delegate(string a, string b) { return b.Length.CompareTo(a.Length); });
                for (int i = 0; i < dirs.Length; i++)
                {
                    try
                    {
                        if (Directory.GetFileSystemEntries(dirs[i]).Length == 0)
                        {
                            Directory.Delete(dirs[i]);
                        }
                    }
                    catch { }
                }
            }
            catch { }
        }

        public static void WriteSyncConfig(string suwayomiDir, string sessionToken)
        {
            string webUiDir = GetWebUiDir(suwayomiDir);
            Directory.CreateDirectory(webUiDir);

            Dictionary<string, object> syncCfg = new Dictionary<string, object>();
            syncCfg["apiBase"] = Program.SyncApiBase;
            syncCfg["token"] = sessionToken;
            syncCfg["version"] = Program.AppVersion;
            syncCfg["suwayomiVersion"] = Program.SuwayomiVersion;

            JavaScriptSerializer js = new JavaScriptSerializer();
            string json = js.Serialize(syncCfg);
            File.WriteAllText(Path.Combine(webUiDir, "sync-config.json"), json, new UTF8Encoding(false));
        }

        private static byte[] ReadAllBytes(Stream stream)
        {
            using (MemoryStream ms = new MemoryStream())
            {
                byte[] buffer = new byte[16384];
                int read;
                while ((read = stream.Read(buffer, 0, buffer.Length)) > 0)
                {
                    ms.Write(buffer, 0, read);
                }
                return ms.ToArray();
            }
        }

        private static void WriteBytesIfChanged(string target, byte[] payload)
        {
            if (File.Exists(target))
            {
                try
                {
                    byte[] existing = File.ReadAllBytes(target);
                    if (existing.Length == payload.Length && ComputeSha256(existing) == ComputeSha256(payload))
                    {
                        return;
                    }
                }
                catch { }
            }
            File.WriteAllBytes(target, payload);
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
            cfg["suwayomiUrl"] = Program.SuwayomiUrl;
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

        public static void EnsureDefaultCredentialsInConfig()
        {
            string builtInId = (BuiltInOAuthConfig.DesktopClientId ?? "").Trim();
            if (builtInId.Length == 0 ||
                string.Equals(builtInId, Program.PlaceholderClientId, StringComparison.OrdinalIgnoreCase))
            {
                return;
            }

            Dictionary<string, object> cfg = LoadConfig();
            if (!HasValidClientId(cfg))
            {
                SaveConfig(builtInId, BuiltInOAuthConfig.DesktopClientSecret ?? "");
            }
        }

        public static bool IsUsingBuiltInCredentials(Dictionary<string, object> cfg)
        {
            string builtInId = (BuiltInOAuthConfig.DesktopClientId ?? "").Trim();
            if (builtInId.Length == 0 || !cfg.ContainsKey("googleClientId") || cfg["googleClientId"] == null)
            {
                return false;
            }
            string currentId = Convert.ToString(cfg["googleClientId"]).Trim();
            return string.Equals(currentId, builtInId, StringComparison.Ordinal);
        }

        public static void SaveConfig(string clientId, string clientSecret)
        {
            string dir = GetSyncStateDir();
            Directory.CreateDirectory(dir);
            Dictionary<string, object> cfg = LoadConfig();
            string trimmedId = (clientId ?? "").Trim();
            string trimmedSecret = (clientSecret ?? "").Trim();

            string existingId = cfg.ContainsKey("googleClientId") ? Convert.ToString(cfg["googleClientId"]).Trim() : "";
            string existingSecret = cfg.ContainsKey("googleClientSecret") ? Convert.ToString(cfg["googleClientSecret"]).Trim() : "";

            cfg["googleClientId"] = trimmedId;
            if (trimmedSecret.Length > 0)
            {
                cfg["googleClientSecret"] = trimmedSecret;
            }
            else if (string.Equals(trimmedId, existingId, StringComparison.Ordinal) && existingSecret.Length > 0)
            {
                cfg["googleClientSecret"] = existingSecret;
            }
            else
            {
                cfg["googleClientSecret"] = "";
            }

            if (!cfg.ContainsKey("suwayomiUrl") || string.IsNullOrWhiteSpace(Convert.ToString(cfg["suwayomiUrl"])))
            {
                cfg["suwayomiUrl"] = Program.SuwayomiUrl;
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

        public static Dictionary<string, object> LoadLauncherState()
        {
            Dictionary<string, object> state = new Dictionary<string, object>();
            state["autoSync"] = true;
            state["lastSyncedAt"] = "";

            string path = GetLauncherStatePath();
            if (!File.Exists(path))
            {
                return state;
            }
            try
            {
                string raw = File.ReadAllText(path, Encoding.UTF8);
                JavaScriptSerializer js = new JavaScriptSerializer();
                Dictionary<string, object> loaded = js.Deserialize<Dictionary<string, object>>(raw);
                if (loaded != null)
                {
                    if (loaded.ContainsKey("autoSync") && loaded["autoSync"] is bool)
                    {
                        state["autoSync"] = (bool)loaded["autoSync"];
                    }
                    if (loaded.ContainsKey("lastSyncedAt") && loaded["lastSyncedAt"] != null)
                    {
                        state["lastSyncedAt"] = Convert.ToString(loaded["lastSyncedAt"]);
                    }
                }
            }
            catch { }
            return state;
        }

        public static void SaveLauncherState(bool autoSync, string lastSyncedAt)
        {
            try
            {
                string dir = GetSyncStateDir();
                Directory.CreateDirectory(dir);
                Dictionary<string, object> state = new Dictionary<string, object>();
                state["autoSync"] = autoSync;
                state["lastSyncedAt"] = lastSyncedAt ?? "";
                JavaScriptSerializer js = new JavaScriptSerializer();
                File.WriteAllText(GetLauncherStatePath(), js.Serialize(state), new UTF8Encoding(false));
            }
            catch { }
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

        public static string MaskClientId(Dictionary<string, object> cfg)
        {
            if (!HasValidClientId(cfg)) return "";
            string id = Convert.ToString(cfg["googleClientId"]).Trim();
            if (id.Length <= 14) return "***";
            return id.Substring(0, 6) + "..." + id.Substring(id.Length - 6);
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
            req.UserAgent = "TachiMeowmi-Windows-Launcher/2.0";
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
                        if (total > 0 && onProgress != null)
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

        // Merges extracted Suwayomi-Server into targetDir without wiping data\, webUI\, or TachiMeowmi.exe.
        public static void ExtractSuwayomiZipMerge(string zipPath, string targetDir)
        {
            string tempExtract = Path.Combine(GetTempDir(), "tachimeowmi-suwayomi-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(tempExtract);
            try
            {
                ZipFile.ExtractToDirectory(zipPath, tempExtract);
                string sourceRoot = tempExtract;
                string[] topDirs = Directory.GetDirectories(tempExtract);
                string[] topFiles = Directory.GetFiles(tempExtract);
                if (topDirs.Length == 1 && topFiles.Length == 0)
                {
                    sourceRoot = topDirs[0];
                }

                Directory.CreateDirectory(targetDir);
                string fullSource = Path.GetFullPath(sourceRoot).TrimEnd(Path.DirectorySeparatorChar) +
                    Path.DirectorySeparatorChar;
                string dataPrefix = "data" + Path.DirectorySeparatorChar;

                string[] allFiles = Directory.GetFiles(sourceRoot, "*", SearchOption.AllDirectories);
                for (int i = 0; i < allFiles.Length; i++)
                {
                    string src = allFiles[i];
                    string rel = Path.GetFullPath(src).Substring(fullSource.Length);
                    if (string.Equals(rel, "TachiMeowmi.exe", StringComparison.OrdinalIgnoreCase))
                    {
                        continue;
                    }
                    string dst = Path.Combine(targetDir, rel);
                    if (rel.StartsWith(dataPrefix, StringComparison.OrdinalIgnoreCase) && File.Exists(dst))
                    {
                        continue;
                    }
                    string dstParent = Path.GetDirectoryName(dst);
                    if (!string.IsNullOrEmpty(dstParent) && !Directory.Exists(dstParent))
                    {
                        Directory.CreateDirectory(dstParent);
                    }
                    File.Copy(src, dst, true);
                }
            }
            finally
            {
                if (Directory.Exists(tempExtract))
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

    class SyncCommandResult
    {
        public bool Ok;
        public int HttpStatus;
        public string Error;
        public string Summary;
        public Dictionary<string, object> Status;
    }

    class SyncService : IDisposable
    {
        private readonly object stateLock = new object();
        private bool autoSync;
        private bool isBusy;
        private bool disposed;
        private string statusText;
        private string lastSyncedAt;
        private System.Threading.Timer autoSyncTimer;

        public SyncService()
        {
            Dictionary<string, object> state = BridgeHelper.LoadLauncherState();
            autoSync = (bool)state["autoSync"];
            lastSyncedAt = Convert.ToString(state["lastSyncedAt"]);
            statusText = BuildIdleStatusText();

            int intervalMs = 15 * 60 * 1000;
            autoSyncTimer = new System.Threading.Timer(OnAutoSyncTick, null, intervalMs, intervalMs);
        }

        private string BuildIdleStatusText()
        {
            Dictionary<string, object> cfg = BridgeHelper.LoadConfig();
            bool hasCreds = BridgeHelper.HasValidClientId(cfg);
            bool signedIn = File.Exists(BridgeHelper.GetTokensPath());
            if (signedIn) return "Connected to Google Drive.";
            if (hasCreds) return "Credentials saved. Sign in to connect Google Drive.";
            return "Add Google Desktop credentials to enable Drive sync.";
        }

        public Dictionary<string, object> GetStatusSnapshot()
        {
            BridgeHelper.EnsureDefaultCredentialsInConfig();
            Dictionary<string, object> cfg = BridgeHelper.LoadConfig();
            bool hasCreds = BridgeHelper.HasValidClientId(cfg);
            bool signedIn = File.Exists(BridgeHelper.GetTokensPath());
            string masked = BridgeHelper.MaskClientId(cfg);

            lock (stateLock)
            {
                Dictionary<string, object> status = new Dictionary<string, object>();
                status["available"] = true;
                status["hasCredentials"] = hasCreds;
                status["usingBuiltInCredentials"] = BridgeHelper.IsUsingBuiltInCredentials(cfg);
                status["isSignedIn"] = signedIn;
                status["autoSync"] = autoSync;
                status["isBusy"] = isBusy;
                status["statusText"] = statusText ?? "";
                status["lastSyncedAt"] = lastSyncedAt ?? "";
                status["clientIdMasked"] = masked;
                return status;
            }
        }

        public SyncCommandResult SaveCredentials(string clientId, string clientSecret)
        {
            SyncCommandResult res = new SyncCommandResult();
            string trimmedId = (clientId ?? "").Trim();
            if (string.IsNullOrEmpty(trimmedId) ||
                string.Equals(trimmedId, Program.PlaceholderClientId, StringComparison.OrdinalIgnoreCase))
            {
                res.Ok = false;
                res.HttpStatus = 400;
                res.Error = "Please enter a valid Google Desktop Client ID.";
                res.Status = GetStatusSnapshot();
                return res;
            }

            try
            {
                BridgeHelper.SaveConfig(trimmedId, clientSecret);
                lock (stateLock)
                {
                    statusText = File.Exists(BridgeHelper.GetTokensPath())
                        ? "Credentials updated. Connected to Google Drive."
                        : "Credentials saved. Sign in with Google to connect Drive.";
                }
                res.Ok = true;
                res.HttpStatus = 200;
                res.Error = null;
                res.Status = GetStatusSnapshot();
                return res;
            }
            catch (Exception ex)
            {
                res.Ok = false;
                res.HttpStatus = 500;
                res.Error = "Could not save credentials: " + ex.Message;
                res.Status = GetStatusSnapshot();
                return res;
            }
        }

        public Dictionary<string, object> SetAutoSync(bool enabled)
        {
            string savedTime;
            lock (stateLock)
            {
                autoSync = enabled;
                savedTime = lastSyncedAt;
            }
            BridgeHelper.SaveLauncherState(enabled, savedTime);
            return GetStatusSnapshot();
        }

        public SyncCommandResult RunBridgeCommand(string command)
        {
            SyncCommandResult res = new SyncCommandResult();
            Dictionary<string, object> cfg = BridgeHelper.LoadConfig();

            if (string.Equals(command, "login", StringComparison.Ordinal))
            {
                if (!BridgeHelper.HasValidClientId(cfg))
                {
                    res.Ok = false;
                    res.HttpStatus = 400;
                    res.Error = "Save your Google Desktop credentials first.";
                    res.Summary = "";
                    res.Status = GetStatusSnapshot();
                    return res;
                }
            }
            else if (string.Equals(command, "sync", StringComparison.Ordinal))
            {
                if (!File.Exists(BridgeHelper.GetTokensPath()))
                {
                    res.Ok = false;
                    res.HttpStatus = 400;
                    res.Error = "Sign in with Google first.";
                    res.Summary = "";
                    res.Status = GetStatusSnapshot();
                    return res;
                }
            }
            else
            {
                res.Ok = false;
                res.HttpStatus = 400;
                res.Error = "Unsupported sync command.";
                res.Summary = "";
                res.Status = GetStatusSnapshot();
                return res;
            }

            lock (stateLock)
            {
                if (isBusy)
                {
                    res.Ok = false;
                    res.HttpStatus = 409;
                    res.Error = "Another sync operation is already running.";
                    res.Summary = "";
                    res.Status = GetStatusSnapshotLocked();
                    return res;
                }
                isBusy = true;
                statusText = (command == "login")
                    ? "Sign-in window opened in your browser..."
                    : "Syncing library with Google Drive...";
            }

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

                    string nowIso = DateTime.UtcNow.ToString("yyyy-MM-ddTHH:mm:ssZ");
                    string timeLabel = DateTime.Now.ToString("HH:mm");
                    string okSummary = !string.IsNullOrEmpty(summary)
                        ? summary
                        : ((command == "login") ? "Connected to Google Drive." : "Sync completed at " + timeLabel);

                    bool currentAuto;
                    string savedTime;
                    lock (stateLock)
                    {
                        statusText = okSummary;
                        if (command == "sync")
                        {
                            lastSyncedAt = nowIso;
                        }
                        currentAuto = autoSync;
                        savedTime = lastSyncedAt;
                    }
                    if (command == "sync")
                    {
                        BridgeHelper.SaveLauncherState(currentAuto, savedTime);
                    }

                    res.Ok = true;
                    res.HttpStatus = 200;
                    res.Error = null;
                    res.Summary = okSummary;
                }
            }
            catch (Exception ex)
            {
                lock (stateLock)
                {
                    statusText = ex.Message;
                }
                res.Ok = false;
                res.HttpStatus = 500;
                res.Error = ex.Message;
                res.Summary = "";
            }
            finally
            {
                lock (stateLock)
                {
                    isBusy = false;
                }
                res.Status = GetStatusSnapshot();
            }

            return res;
        }

        private Dictionary<string, object> GetStatusSnapshotLocked()
        {
            BridgeHelper.EnsureDefaultCredentialsInConfig();
            Dictionary<string, object> cfg = BridgeHelper.LoadConfig();
            Dictionary<string, object> status = new Dictionary<string, object>();
            status["available"] = true;
            status["hasCredentials"] = BridgeHelper.HasValidClientId(cfg);
            status["usingBuiltInCredentials"] = BridgeHelper.IsUsingBuiltInCredentials(cfg);
            status["isSignedIn"] = File.Exists(BridgeHelper.GetTokensPath());
            status["autoSync"] = autoSync;
            status["isBusy"] = isBusy;
            status["statusText"] = statusText ?? "";
            status["lastSyncedAt"] = lastSyncedAt ?? "";
            status["clientIdMasked"] = BridgeHelper.MaskClientId(cfg);
            return status;
        }

        private string EnsurePythonEmbeddedOrSystem()
        {
            string existing = BridgeHelper.ResolvePythonExe();
            if (!string.IsNullOrEmpty(existing))
            {
                return existing;
            }

            lock (stateLock)
            {
                statusText = "Downloading portable Python helper (~11 MB, one-time)...";
            }

            string zipPath = Path.Combine(BridgeHelper.GetTempDir(), "tachimeowmi-py-embed.zip");
            BridgeHelper.DownloadFileWithProgress(Program.PythonEmbedUrl, zipPath, null);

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

        private void OnAutoSyncTick(object state)
        {
            bool shouldRun;
            lock (stateLock)
            {
                shouldRun = !disposed && autoSync && !isBusy;
            }
            if (!shouldRun) return;
            if (!File.Exists(BridgeHelper.GetTokensPath())) return;
            if (!BridgeHelper.TestSuwayomiGraphQL(BridgeHelper.GetSuwayomiBaseUrl())) return;
            RunBridgeCommand("sync");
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

        public void Dispose()
        {
            lock (stateLock)
            {
                disposed = true;
            }
            if (autoSyncTimer != null)
            {
                autoSyncTimer.Dispose();
                autoSyncTimer = null;
            }
        }
    }

    class SyncHttpServer : IDisposable
    {
        private const string AllowedOrigin = "http://127.0.0.1:4567";
        private const int MaxBodyBytes = 65536;

        private readonly string prefix;
        private readonly string sessionToken;
        private readonly SyncService syncService;
        private readonly JavaScriptSerializer serializer = new JavaScriptSerializer();
        private HttpListener listener;
        private Thread acceptThread;
        private volatile bool running;

        public SyncHttpServer(string prefix, string sessionToken, SyncService syncService)
        {
            this.prefix = prefix;
            this.sessionToken = sessionToken;
            this.syncService = syncService;
        }

        public void Start()
        {
            if (running) return;
            listener = new HttpListener();
            listener.Prefixes.Add(prefix);
            listener.Start();
            running = true;

            acceptThread = new Thread(AcceptLoop);
            acceptThread.IsBackground = true;
            acceptThread.Name = "TachiMeowmiSyncApi";
            acceptThread.Start();
        }

        private void AcceptLoop()
        {
            while (running)
            {
                HttpListenerContext ctx;
                try
                {
                    ctx = listener.GetContext();
                }
                catch
                {
                    if (!running) break;
                    continue;
                }

                ThreadPool.QueueUserWorkItem(HandleRequestCallback, ctx);
            }
        }

        private void HandleRequestCallback(object state)
        {
            HttpListenerContext ctx = (HttpListenerContext)state;
            try
            {
                HandleRequest(ctx);
            }
            catch (Exception ex)
            {
                try
                {
                    Dictionary<string, object> err = new Dictionary<string, object>();
                    err["ok"] = false;
                    err["error"] = ex.Message;
                    WriteJson(ctx.Response, 500, err);
                }
                catch { }
            }
        }

        private void HandleRequest(HttpListenerContext ctx)
        {
            HttpListenerRequest req = ctx.Request;
            HttpListenerResponse resp = ctx.Response;

            string origin = req.Headers["Origin"];
            bool originPresent = !string.IsNullOrEmpty(origin);
            bool originAllowed = originPresent && string.Equals(origin, AllowedOrigin, StringComparison.Ordinal);

            if (originAllowed)
            {
                resp.Headers["Access-Control-Allow-Origin"] = AllowedOrigin;
                resp.Headers["Access-Control-Allow-Headers"] = "Content-Type, X-Meowmi-Token";
                resp.Headers["Access-Control-Allow-Methods"] = "GET, POST, OPTIONS";
                resp.Headers["Vary"] = "Origin";
            }

            resp.Headers["Cache-Control"] = "no-store";
            resp.Headers["X-Content-Type-Options"] = "nosniff";

            string method = (req.HttpMethod ?? "").ToUpperInvariant();
            if (method == "OPTIONS")
            {
                if (!originAllowed)
                {
                    WriteError(resp, 403, "Origin not allowed.");
                    return;
                }
                resp.StatusCode = 204;
                resp.Close();
                return;
            }

            if (originPresent && !originAllowed)
            {
                WriteError(resp, 403, "Origin not allowed.");
                return;
            }

            string providedToken = req.Headers["X-Meowmi-Token"];
            if (!BridgeHelper.FixedTimeEquals(providedToken, sessionToken))
            {
                WriteError(resp, 403, "Invalid or missing token.");
                return;
            }

            string path = (req.Url != null ? req.Url.AbsolutePath : "").TrimEnd('/').ToLowerInvariant();
            if (method == "GET" && path == "/sync/status")
            {
                WriteJson(resp, 200, syncService.GetStatusSnapshot());
                return;
            }

            if (method == "POST" && path == "/sync/credentials")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                if (body == null)
                {
                    Dictionary<string, object> bad = new Dictionary<string, object>();
                    bad["ok"] = false;
                    bad["error"] = "Invalid JSON payload.";
                    bad["status"] = syncService.GetStatusSnapshot();
                    WriteJson(resp, 400, bad);
                    return;
                }

                string clientId = body.ContainsKey("clientId") && body["clientId"] != null
                    ? Convert.ToString(body["clientId"]) : "";
                string clientSecret = body.ContainsKey("clientSecret") && body["clientSecret"] != null
                    ? Convert.ToString(body["clientSecret"]) : "";

                SyncCommandResult res = syncService.SaveCredentials(clientId, clientSecret);
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = res.Ok;
                payload["error"] = res.Error;
                payload["status"] = res.Status;
                WriteJson(resp, res.HttpStatus, payload);
                return;
            }

            if (method == "POST" && path == "/sync/login")
            {
                SyncCommandResult res = syncService.RunBridgeCommand("login");
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = res.Ok;
                payload["error"] = res.Error;
                payload["status"] = res.Status;
                WriteJson(resp, res.HttpStatus, payload);
                return;
            }

            if (method == "POST" && path == "/sync/run")
            {
                SyncCommandResult res = syncService.RunBridgeCommand("sync");
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = res.Ok;
                payload["error"] = res.Error;
                payload["summary"] = res.Summary ?? "";
                payload["status"] = res.Status;
                WriteJson(resp, res.HttpStatus, payload);
                return;
            }

            if (method == "POST" && path == "/sync/autosync")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                if (body == null || !body.ContainsKey("enabled") || !(body["enabled"] is bool))
                {
                    Dictionary<string, object> bad = new Dictionary<string, object>();
                    bad["ok"] = false;
                    bad["error"] = "Expected boolean field 'enabled'.";
                    bad["status"] = syncService.GetStatusSnapshot();
                    WriteJson(resp, 400, bad);
                    return;
                }

                bool enabled = (bool)body["enabled"];
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = true;
                payload["status"] = syncService.SetAutoSync(enabled);
                WriteJson(resp, 200, payload);
                return;
            }

            WriteError(resp, 404, "Endpoint not found.");
        }

        private Dictionary<string, object> ReadJsonBody(HttpListenerRequest req)
        {
            if (req.ContentLength64 > MaxBodyBytes)
            {
                return null;
            }
            try
            {
                using (MemoryStream ms = new MemoryStream())
                {
                    byte[] buffer = new byte[4096];
                    int total = 0;
                    int read;
                    while ((read = req.InputStream.Read(buffer, 0, buffer.Length)) > 0)
                    {
                        total += read;
                        if (total > MaxBodyBytes)
                        {
                            return null;
                        }
                        ms.Write(buffer, 0, read);
                    }
                    string raw = Encoding.UTF8.GetString(ms.ToArray()).Trim();
                    if (raw.Length == 0) return null;
                    return serializer.Deserialize<Dictionary<string, object>>(raw);
                }
            }
            catch
            {
                return null;
            }
        }

        private void WriteError(HttpListenerResponse resp, int statusCode, string message)
        {
            Dictionary<string, object> err = new Dictionary<string, object>();
            err["ok"] = false;
            err["error"] = message;
            WriteJson(resp, statusCode, err);
        }

        private void WriteJson(HttpListenerResponse resp, int statusCode, object payload)
        {
            string json = serializer.Serialize(payload);
            byte[] bytes = Encoding.UTF8.GetBytes(json);
            resp.StatusCode = statusCode;
            resp.ContentType = "application/json; charset=utf-8";
            resp.ContentLength64 = bytes.Length;
            using (Stream output = resp.OutputStream)
            {
                output.Write(bytes, 0, bytes.Length);
            }
            resp.Close();
        }

        public void Dispose()
        {
            running = false;
            if (listener != null)
            {
                try { listener.Stop(); } catch { }
                try { listener.Close(); } catch { }
                listener = null;
            }
        }
    }

    class GoldProgressBar : Control
    {
        private readonly Color TrackColor = Color.FromArgb(34, 39, 51);
        private readonly Color FillColor = Color.FromArgb(224, 164, 88);
        private readonly System.Windows.Forms.Timer animTimer;
        private int value;
        private bool indeterminate = true;
        private float marqueePos;

        public GoldProgressBar()
        {
            DoubleBuffered = true;
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer, true);
            BackColor = Color.FromArgb(17, 19, 24);
            animTimer = new System.Windows.Forms.Timer();
            animTimer.Interval = 28;
            animTimer.Tick += OnAnimTick;
            animTimer.Start();
        }

        public bool Indeterminate
        {
            get { return indeterminate; }
            set
            {
                if (indeterminate == value) return;
                indeterminate = value;
                if (indeterminate)
                {
                    marqueePos = 0f;
                    animTimer.Start();
                }
                else
                {
                    animTimer.Stop();
                }
                Invalidate();
            }
        }

        public int Value
        {
            get { return value; }
            set
            {
                int clamped = Math.Max(0, Math.Min(100, value));
                if (this.value == clamped && !indeterminate) return;
                this.value = clamped;
                Invalidate();
            }
        }

        private void OnAnimTick(object sender, EventArgs e)
        {
            marqueePos += 0.032f;
            if (marqueePos > 1.35f) marqueePos = -0.35f;
            Invalidate();
        }

        protected override void OnPaint(PaintEventArgs e)
        {
            e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
            using (SolidBrush track = new SolidBrush(TrackColor))
            {
                e.Graphics.FillRectangle(track, 0, 0, Width, Height);
            }

            using (SolidBrush fill = new SolidBrush(FillColor))
            {
                if (indeterminate)
                {
                    int segW = Math.Max(48, Width / 3);
                    int segX = (int)(marqueePos * Width);
                    int drawX = Math.Max(0, segX);
                    int drawRight = Math.Min(Width, segX + segW);
                    if (drawRight > drawX)
                    {
                        e.Graphics.FillRectangle(fill, drawX, 0, drawRight - drawX, Height);
                    }
                }
                else if (value > 0)
                {
                    int fillW = (int)Math.Round((value / 100.0) * Width);
                    if (fillW > 0)
                    {
                        e.Graphics.FillRectangle(fill, 0, 0, Math.Min(Width, fillW), Height);
                    }
                }
            }
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing && animTimer != null)
            {
                animTimer.Stop();
                animTimer.Dispose();
            }
            base.Dispose(disposing);
        }
    }

    class SplashForm : Form
    {
        private readonly Color BgCard = Color.FromArgb(17, 19, 24);
        private readonly Color BorderColor = Color.FromArgb(38, 43, 56);
        private readonly Color TextPrimary = Color.FromArgb(245, 240, 230);
        private readonly Color TextMuted = Color.FromArgb(165, 171, 184);

        private Label lblStatus;
        private GoldProgressBar progressBar;

        public SplashForm(Icon appIcon)
        {
            FormBorderStyle = FormBorderStyle.None;
            StartPosition = FormStartPosition.CenterScreen;
            MaximizeBox = false;
            MinimizeBox = false;
            ShowInTaskbar = true;
            Text = "TachiMeowmi";
            ClientSize = new Size(360, 148);
            BackColor = BgCard;
            ForeColor = TextPrimary;
            DoubleBuffered = true;
            Font = new Font("Segoe UI", 9f, FontStyle.Regular);

            if (appIcon != null)
            {
                Icon = appIcon;
            }

            PictureBox picLogo = new PictureBox();
            picLogo.Bounds = new Rectangle(24, 24, 44, 44);
            picLogo.SizeMode = PictureBoxSizeMode.Zoom;
            picLogo.BackColor = BgCard;
            if (appIcon != null)
            {
                try { picLogo.Image = appIcon.ToBitmap(); } catch { }
            }
            Controls.Add(picLogo);

            Label lblTitle = new Label();
            lblTitle.Text = "TachiMeowmi";
            lblTitle.Font = new Font("Segoe UI", 15f, FontStyle.Bold);
            lblTitle.ForeColor = TextPrimary;
            lblTitle.BackColor = BgCard;
            lblTitle.UseMnemonic = false;
            lblTitle.Bounds = new Rectangle(80, 23, 256, 28);
            Controls.Add(lblTitle);

            Label lblSubtitle = new Label();
            lblSubtitle.Text = "Desktop Manga Reader";
            lblSubtitle.Font = new Font("Segoe UI", 8.5f, FontStyle.Regular);
            lblSubtitle.ForeColor = TextMuted;
            lblSubtitle.BackColor = BgCard;
            lblSubtitle.UseMnemonic = false;
            lblSubtitle.Bounds = new Rectangle(81, 51, 255, 18);
            Controls.Add(lblSubtitle);

            lblStatus = new Label();
            lblStatus.Text = "Opening TachiMeowmi...";
            lblStatus.Font = new Font("Segoe UI", 9f, FontStyle.Regular);
            lblStatus.ForeColor = TextMuted;
            lblStatus.BackColor = BgCard;
            lblStatus.UseMnemonic = false;
            lblStatus.AutoEllipsis = true;
            lblStatus.Bounds = new Rectangle(24, 86, 312, 20);
            Controls.Add(lblStatus);

            progressBar = new GoldProgressBar();
            progressBar.Bounds = new Rectangle(24, 116, 312, 6);
            progressBar.Indeterminate = true;
            Controls.Add(progressBar);
        }

        public void SetStatus(string text, bool indeterminate, int percent)
        {
            if (IsDisposed || Disposing) return;
            if (InvokeRequired)
            {
                try
                {
                    BeginInvoke(new Action<string, bool, int>(SetStatus), text, indeterminate, percent);
                }
                catch { }
                return;
            }
            lblStatus.Text = text ?? "";
            progressBar.Indeterminate = indeterminate;
            if (!indeterminate)
            {
                progressBar.Value = percent;
            }
        }

        protected override void OnPaint(PaintEventArgs e)
        {
            base.OnPaint(e);
            using (Pen border = new Pen(BorderColor, 1f))
            {
                e.Graphics.DrawRectangle(border, 0, 0, Width - 1, Height - 1);
            }
        }
    }

    class LauncherAppContext : ApplicationContext
    {
        private readonly string suwayomiDir;
        private readonly string baseUrl;
        private readonly Icon appIcon;

        private SplashForm splash;
        private NotifyIcon trayIcon;
        private SyncService syncService;
        private SyncHttpServer httpServer;
        private Process suwayomiProcess;
        private volatile bool isQuitting;

        public LauncherAppContext()
        {
            suwayomiDir = BridgeHelper.GetSuwayomiDir();
            baseUrl = BridgeHelper.GetSuwayomiBaseUrl();
            try
            {
                appIcon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
            }
            catch
            {
                appIcon = SystemIcons.Application;
            }

            InitializeTray();

            splash = new SplashForm(appIcon);
            splash.Shown += OnSplashShown;
            splash.Show();
        }

        private void InitializeTray()
        {
            ContextMenuStrip menu = new ContextMenuStrip();
            menu.Items.Add("Open TachiMeowmi", null, delegate { OpenReader(); });
            menu.Items.Add("Sync Now", null, delegate { TriggerTraySync(); });
            menu.Items.Add("Quit TachiMeowmi", null, delegate { Quit(); });

            trayIcon = new NotifyIcon();
            trayIcon.Text = "TachiMeowmi";
            trayIcon.Icon = appIcon;
            trayIcon.ContextMenuStrip = menu;
            trayIcon.Visible = false;
            trayIcon.MouseDoubleClick += delegate(object sender, MouseEventArgs e)
            {
                if (e.Button == MouseButtons.Left)
                {
                    OpenReader();
                }
            };
        }

        private void OnSplashShown(object sender, EventArgs e)
        {
            ThreadPool.QueueUserWorkItem(delegate
            {
                RunStartupSequence();
            });
        }

        private void RunStartupSequence()
        {
            try
            {
                UpdateSplash("Opening TachiMeowmi...", true, 0);

                // 1. Extract embedded Python bridge scripts.
                BridgeHelper.ExtractBridgeResources();

                // 2. Extract embedded custom editorial WebUI and write per-session sync config.
                bool webUiReady = BridgeHelper.ExtractWebUiResource(suwayomiDir);
                if (!webUiReady)
                {
                    throw new InvalidOperationException("Embedded TachiMeowmi WebUI files could not be extracted.");
                }
                string sessionToken = BridgeHelper.GenerateSessionToken();
                BridgeHelper.WriteSyncConfig(suwayomiDir, sessionToken);

                // 3. Download and extract Suwayomi-Server v2.4.2373 on first run.
                if (!BridgeHelper.IsSuwayomiInstalled(suwayomiDir))
                {
                    UpdateSplash("Downloading manga engine...", false, 0);
                    string zipPath = Path.Combine(BridgeHelper.GetTempDir(), "suwayomi-win-launcher.zip");
                    BridgeHelper.DownloadFileWithProgress(Program.SuwayomiZipUrl, zipPath,
                        delegate(int pct, string progressText)
                        {
                            UpdateSplash("Downloading manga engine... " + progressText, false, pct);
                        });

                    UpdateSplash("Extracting manga engine...", true, 0);
                    BridgeHelper.ExtractSuwayomiZipMerge(zipPath, suwayomiDir);
                    try { File.Delete(zipPath); } catch { }
                }

                // 4. Start Suwayomi-Server silently with CUSTOM WebUI and wait up to 45s.
                if (!BridgeHelper.TestSuwayomiGraphQL(baseUrl))
                {
                    UpdateSplash("Starting manga engine...", true, 0);
                    StartSuwayomiHeadless();

                    bool ready = false;
                    for (int i = 0; i < 45; i++)
                    {
                        if (isQuitting) return;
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
                            "The manga engine took too long to start on " + baseUrl + ". Please try again.");
                    }
                }

                // 5. Start locked-down loopback Sync Bridge HTTP API on 127.0.0.1:4568.
                syncService = new SyncService();
                try
                {
                    httpServer = new SyncHttpServer(Program.SyncApiPrefix, sessionToken, syncService);
                    httpServer.Start();
                }
                catch
                {
                    if (httpServer != null)
                    {
                        httpServer.Dispose();
                        httpServer = null;
                    }
                }

                // 6. Open standalone Reader window, close splash, stay quietly in tray.
                PostToUi(delegate
                {
                    if (isQuitting) return;
                    trayIcon.Visible = true;
                    CloseSplash();
                    OpenReader();
                });
            }
            catch (Exception ex)
            {
                PostToUi(delegate
                {
                    CloseSplash();
                    MessageBox.Show(
                        ex.Message,
                        "TachiMeowmi",
                        MessageBoxButtons.OK,
                        MessageBoxIcon.Error);
                    Quit();
                });
            }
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
                "-Dsuwayomi.tachidesk.config.server.webUIFlavor=CUSTOM " +
                "-Dsuwayomi.tachidesk.config.server.systemTrayEnabled=false " +
                "-jar \"" + serverJar + "\"";
            psi.WorkingDirectory = suwayomiDir;
            psi.UseShellExecute = false;
            psi.CreateNoWindow = true;

            suwayomiProcess = Process.Start(psi);
        }

        private void OpenReader()
        {
            try
            {
                BridgeHelper.OpenReaderWindow(baseUrl);
            }
            catch (Exception ex)
            {
                ShowTrayNotice("Could not open reader: " + ex.Message, ToolTipIcon.Error);
            }
        }

        private void TriggerTraySync()
        {
            if (syncService == null) return;
            if (!File.Exists(BridgeHelper.GetTokensPath()))
            {
                ShowTrayNotice("Sign in to Google Drive in TachiMeowmi Settings to sync.", ToolTipIcon.Info);
                OpenReader();
                return;
            }

            ThreadPool.QueueUserWorkItem(delegate
            {
                SyncCommandResult result = syncService.RunBridgeCommand("sync");
                if (result.Ok)
                {
                    string msg = !string.IsNullOrEmpty(result.Summary) ? result.Summary : "Library synced.";
                    ShowTrayNotice(msg, ToolTipIcon.Info);
                }
                else
                {
                    string err = !string.IsNullOrEmpty(result.Error) ? result.Error : "Sync failed.";
                    ShowTrayNotice(err, ToolTipIcon.Warning);
                }
            });
        }

        private void ShowTrayNotice(string message, ToolTipIcon icon)
        {
            PostToUi(delegate
            {
                if (trayIcon == null || isQuitting) return;
                trayIcon.BalloonTipTitle = "TachiMeowmi";
                trayIcon.BalloonTipText = message;
                trayIcon.BalloonTipIcon = icon;
                trayIcon.ShowBalloonTip(3500);
            });
        }

        private void UpdateSplash(string text, bool indeterminate, int percent)
        {
            SplashForm form = splash;
            if (form != null && !form.IsDisposed)
            {
                form.SetStatus(text, indeterminate, percent);
            }
        }

        private void CloseSplash()
        {
            if (splash != null)
            {
                try
                {
                    splash.Shown -= OnSplashShown;
                    splash.Close();
                    splash.Dispose();
                }
                catch { }
                splash = null;
            }
        }

        private void PostToUi(Action action)
        {
            SplashForm target = splash;
            if (target != null && target.IsHandleCreated && !target.IsDisposed)
            {
                try
                {
                    target.BeginInvoke(action);
                    return;
                }
                catch { }
            }

            if (trayIcon != null && trayIcon.ContextMenuStrip != null &&
                trayIcon.ContextMenuStrip.IsHandleCreated && !trayIcon.ContextMenuStrip.IsDisposed)
            {
                try
                {
                    trayIcon.ContextMenuStrip.BeginInvoke(action);
                    return;
                }
                catch { }
            }

            action();
        }

        private void Quit()
        {
            if (isQuitting) return;
            isQuitting = true;

            CloseSplash();

            if (httpServer != null)
            {
                httpServer.Dispose();
                httpServer = null;
            }
            if (syncService != null)
            {
                syncService.Dispose();
                syncService = null;
            }
            if (trayIcon != null)
            {
                trayIcon.Visible = false;
                trayIcon.Dispose();
                trayIcon = null;
            }
            if (suwayomiProcess != null && !suwayomiProcess.HasExited)
            {
                try
                {
                    suwayomiProcess.Kill();
                    suwayomiProcess.WaitForExit(3000);
                }
                catch { }
                suwayomiProcess = null;
            }

            ExitThread();
        }
    }
}
