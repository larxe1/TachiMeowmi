using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Globalization;
using System.IO;
using System.IO.Compression;
using System.Net;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Web.Script.Serialization;
using System.Windows.Forms;

namespace TachiMeowmiLauncher
{
#if !HAS_APP_VERSION_INFO
    internal static class BuiltInAppVersion
    {
        public const string Version = "1.0.3";
        public const int Build = 8;
    }
#endif

    static class Program
    {
        [DllImport("user32.dll")]
        private static extern bool SetProcessDPIAware();

        public const string AppVersion = BuiltInAppVersion.Version;
        public const int AppBuild = BuiltInAppVersion.Build;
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

            int waitPid = ParseWaitPidArg(args);
            if (waitPid > 0)
            {
                UpdateHelper.WaitForPreviousProcess(waitPid, 15000);
                UpdateHelper.CleanupUpdateArtifacts(Application.ExecutablePath, true);
            }

            bool createdNew;
            using (Mutex singleInstanceMutex = new Mutex(true, SingleInstanceMutexName, out createdNew))
            {
                bool ownsMutex = createdNew;
                if (!ownsMutex && waitPid > 0)
                {
                    try
                    {
                        ownsMutex = singleInstanceMutex.WaitOne(10000);
                    }
                    catch (AbandonedMutexException)
                    {
                        ownsMutex = true;
                    }
                }

                if (!ownsMutex)
                {
                    try
                    {
                        BridgeHelper.OpenReaderWindow(BridgeHelper.GetSuwayomiBaseUrl());
                    }
                    catch { }
                    return 0;
                }

                UpdateHelper.CleanupUpdateArtifacts(Application.ExecutablePath, false);

                int ownerThreadId = Thread.CurrentThread.ManagedThreadId;
                bool mutexReleased = false;
                object mutexLock = new object();
                Action releaseMutex = delegate
                {
                    lock (mutexLock)
                    {
                        if (mutexReleased) return;
                        if (Thread.CurrentThread.ManagedThreadId != ownerThreadId)
                        {
                            BridgeHelper.Log(
                                "Refused off-thread ReleaseMutex call from thread " +
                                Thread.CurrentThread.ManagedThreadId +
                                " (owner " + ownerThreadId + ").");
                            return;
                        }
                        try
                        {
                            singleInstanceMutex.ReleaseMutex();
                            mutexReleased = true;
                        }
                        catch (Exception ex)
                        {
                            BridgeHelper.Log("ReleaseMutex failed: " + ex.Message);
                        }
                    }
                };

                try
                {
                    Application.EnableVisualStyles();
                    Application.SetCompatibleTextRenderingDefault(false);
                    Application.Run(new LauncherAppContext(releaseMutex));
                    GC.KeepAlive(singleInstanceMutex);
                }
                finally
                {
                    releaseMutex();
                }
            }
            return 0;
        }

        private static int ParseWaitPidArg(string[] args)
        {
            if (args == null || args.Length == 0) return -1;
            for (int i = 0; i < args.Length; i++)
            {
                string arg = args[i] ?? "";
                if (string.Equals(arg, "--wait-pid", StringComparison.OrdinalIgnoreCase) && i + 1 < args.Length)
                {
                    int pid;
                    if (int.TryParse(args[i + 1], out pid) && pid > 0)
                    {
                        return pid;
                    }
                }
                else if (arg.StartsWith("--wait-pid=", StringComparison.OrdinalIgnoreCase))
                {
                    int pid;
                    if (int.TryParse(arg.Substring("--wait-pid=".Length), out pid) && pid > 0)
                    {
                        return pid;
                    }
                }
            }
            return -1;
        }

        private static int RunSelfTest()
        {
            List<string> extracted = new List<string>();
            List<string> selfTestErrors = new List<string>();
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

            RunUnitSelfChecks(selfTestErrors);

            bool suwayomiInstalled = BridgeHelper.IsSuwayomiInstalled(suwayomiDir);
            string pythonExe = BridgeHelper.ResolvePythonExe();
            bool selfTestsPassed = selfTestErrors.Count == 0;
            bool ok = (extracted.Count == BridgeFiles.Length) &&
                      webUiExtracted &&
                      selfTestsPassed &&
                      string.IsNullOrEmpty(errorMessage);

            Dictionary<string, object> result = new Dictionary<string, object>();
            result["ok"] = ok;
            result["appVersion"] = AppVersion;
            result["appBuild"] = AppBuild;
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
            result["selfTestsPassed"] = selfTestsPassed;
            result["selfTestErrors"] = selfTestErrors;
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

        private static void RunUnitSelfChecks(List<string> errors)
        {
            string appVer = AppVersion;
            int appBuild = AppBuild;
            if (string.IsNullOrWhiteSpace(appVer))
                errors.Add("AppVersion is empty");
            if (appBuild < 0)
                errors.Add("AppBuild is negative");

            // Version comparison checks
            if (UpdateHelper.CompareSemver("1.0.3", "1.0.2") <= 0)
                errors.Add("CompareSemver(1.0.3, 1.0.2) should be > 0");
            if (UpdateHelper.CompareSemver("v1.10.0", "1.2.9") <= 0)
                errors.Add("CompareSemver(v1.10.0, 1.2.9) should be > 0");
            if (UpdateHelper.CompareSemver("1.0.0", "1.0.0-beta") != 0)
                errors.Add("CompareSemver(1.0.0, 1.0.0-beta) should be 0");
            if (UpdateHelper.CompareSemver("1.0.2", "1.0.3") >= 0)
                errors.Add("CompareSemver(1.0.2, 1.0.3) should be < 0");

            if (!UpdateHelper.IsNewerRelease(9, "1.0.0", 8, "1.0.9"))
                errors.Add("IsNewerRelease should prefer higher build");
            if (!UpdateHelper.IsNewerRelease(8, "1.0.4", 8, "1.0.3"))
                errors.Add("IsNewerRelease should compare semver on equal build");
            if (!UpdateHelper.IsNewerRelease(0, "1.0.4", 8, "1.0.3"))
                errors.Add("IsNewerRelease should compare semver when remote build <= 0");
            if (UpdateHelper.IsNewerRelease(8, "1.0.3", 8, "1.0.3"))
                errors.Add("IsNewerRelease should be false for equal version/build");
            if (UpdateHelper.IsNewerRelease(7, "1.0.9", 8, "1.0.3"))
                errors.Add("IsNewerRelease should be false for lower positive build");

            // Asset name & manifest validation checks
            if (!UpdateHelper.IsValidAssetName("TachiMeowmi.exe"))
                errors.Add("IsValidAssetName should accept TachiMeowmi.exe");
            if (UpdateHelper.IsValidAssetName("Tachi Meowmi.exe"))
                errors.Add("IsValidAssetName should reject spaces");
            if (UpdateHelper.IsValidAssetName("../TachiMeowmi.exe"))
                errors.Add("IsValidAssetName should reject parent traversal");
            if (UpdateHelper.IsValidAssetName("sub/TachiMeowmi.exe"))
                errors.Add("IsValidAssetName should reject slash");
            if (UpdateHelper.IsValidAssetName("sub\\TachiMeowmi.exe"))
                errors.Add("IsValidAssetName should reject backslash");
            if (UpdateHelper.IsValidAssetName("TachiMeowmi.apk"))
                errors.Add("IsValidAssetName should reject non-exe");

            if (UpdateHelper.ParseVersionJson("") != null)
                errors.Add("ParseVersionJson should reject empty body");
            if (UpdateHelper.ParseVersionJson("<html>err</html>") != null)
                errors.Add("ParseVersionJson should reject HTML");

            string sampleSha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
            string expectedDriveExeUrl = UpdateHelper.BuildDriveDownloadUrl(UpdateHelper.DriveWindowsExeFileId);
            string expectedGhExeUrl = "https://github.com/larxe1/TachiMeowmi/releases/download/v1.2.3/TachiMeowmi.exe";
            if (!string.Equals(UpdateHelper.DriveVersionJsonFileId, "1mb-ZMbRAxcFbGnsjV5kOXiW1695soxam", StringComparison.Ordinal))
                errors.Add("DriveVersionJsonFileId mismatch");
            if (!string.Equals(UpdateHelper.DriveWindowsExeFileId, "1MH1-hDs30bR5xweHm5WUt0lownbTJSh5", StringComparison.Ordinal))
                errors.Add("DriveWindowsExeFileId mismatch");

            string sampleManifest =
                "{\"version\":\"v1.2.3\",\"build\":12,\"releaseNotes\":\"Notes\"," +
                "\"windowsAssetName\":\"TachiMeowmi.exe\",\"windowsSizeBytes\":12345," +
                "\"windowsSha256\":\"" + sampleSha.ToUpperInvariant() + "\"}";
            RemoteWindowsRelease parsed = UpdateHelper.ParseVersionJson(sampleManifest);
            if (parsed == null || parsed.Version != "1.2.3" || parsed.Build != 12 ||
                parsed.SizeBytes != 12345 || parsed.Sha256 != sampleSha || !parsed.FromManifest ||
                parsed.DownloadUrl != expectedGhExeUrl ||
                parsed.FallbackDownloadUrl != expectedDriveExeUrl)
            {
                errors.Add("ParseVersionJson valid manifest check failed");
            }

            RemoteWindowsRelease parsedFromDrive = UpdateHelper.ParseVersionJson(sampleManifest, true);
            if (parsedFromDrive == null ||
                parsedFromDrive.DriveWindowsFileId != UpdateHelper.DriveWindowsExeFileId ||
                parsedFromDrive.DownloadUrl != expectedDriveExeUrl ||
                parsedFromDrive.FallbackDownloadUrl != expectedGhExeUrl)
            {
                errors.Add("ParseVersionJson Google Drive default ordering check failed");
            }

            string customDriveId = "1CustomDriveExeId_123456789";
            string sampleManifestWithDriveId =
                "{\"version\":\"v1.2.3\",\"build\":12,\"releaseNotes\":\"Notes\"," +
                "\"windowsAssetName\":\"TachiMeowmi.exe\",\"windowsSizeBytes\":12345," +
                "\"windowsSha256\":\"" + sampleSha + "\"," +
                "\"driveWindowsFileId\":\"" + customDriveId + "\"}";
            RemoteWindowsRelease parsedWithDriveId = UpdateHelper.ParseVersionJson(sampleManifestWithDriveId, false);
            if (parsedWithDriveId == null ||
                parsedWithDriveId.DriveWindowsFileId != customDriveId ||
                parsedWithDriveId.DownloadUrl != UpdateHelper.BuildDriveDownloadUrl(customDriveId) ||
                parsedWithDriveId.FallbackDownloadUrl != expectedGhExeUrl)
            {
                errors.Add("ParseVersionJson explicit driveWindowsFileId check failed");
            }

            string sampleManifestWithBadDriveId =
                "{\"version\":\"v1.2.3\",\"build\":12,\"windowsAssetName\":\"TachiMeowmi.exe\"," +
                "\"windowsSha256\":\"" + sampleSha + "\",\"driveWindowsFileId\":\"../bad\"}";
            if (UpdateHelper.ParseVersionJson(sampleManifestWithBadDriveId, true) != null)
                errors.Add("ParseVersionJson should reject invalid driveWindowsFileId");

            string sampleApiJson =
                "{\"tag_name\":\"v1.2.3\",\"body\":\"Notes\",\"assets\":[{" +
                "\"name\":\"TachiMeowmi.exe\",\"size\":12345," +
                "\"digest\":\"sha256:" + sampleSha + "\"," +
                "\"browser_download_url\":\"" + expectedGhExeUrl + "\"}]}";
            RemoteWindowsRelease parsedApi = UpdateHelper.ParseLatestReleaseApi(sampleApiJson);
            if (parsedApi == null ||
                parsedApi.DownloadUrl != expectedGhExeUrl ||
                parsedApi.FallbackDownloadUrl != expectedDriveExeUrl)
            {
                errors.Add("ParseLatestReleaseApi fallback URL check failed");
            }

            List<string> driveFirstCandidates = UpdateHelper.BuildCandidateDownloadUrls(parsedFromDrive);
            if (driveFirstCandidates.Count != 2 ||
                driveFirstCandidates[0] != expectedDriveExeUrl ||
                driveFirstCandidates[1] != expectedGhExeUrl)
            {
                errors.Add("BuildCandidateDownloadUrls Drive-first ordering check failed");
            }
            List<string> ghFirstCandidates = UpdateHelper.BuildCandidateDownloadUrls(parsed);
            if (ghFirstCandidates.Count != 2 ||
                ghFirstCandidates[0] != expectedGhExeUrl ||
                ghFirstCandidates[1] != expectedDriveExeUrl)
            {
                errors.Add("BuildCandidateDownloadUrls GitHub-first ordering check failed");
            }

            // Token / CORS / tokens.json helpers
            if (!BridgeHelper.FixedTimeEquals("abc123", "abc123"))
                errors.Add("FixedTimeEquals equal failed");
            if (BridgeHelper.FixedTimeEquals("abc123", "abc124"))
                errors.Add("FixedTimeEquals unequal failed");
            if (BridgeHelper.FixedTimeEquals("abc", "abcd"))
                errors.Add("FixedTimeEquals length mismatch failed");
            if (BridgeHelper.FixedTimeEquals(null, "abc"))
                errors.Add("FixedTimeEquals null failed");

            if (!SyncHttpServer.IsAllowedOrigin("http://127.0.0.1:4567"))
                errors.Add("IsAllowedOrigin should allow 127.0.0.1:4567");
            if (!SyncHttpServer.IsAllowedOrigin("http://localhost:4567"))
                errors.Add("IsAllowedOrigin should allow localhost:4567");
            if (SyncHttpServer.IsAllowedOrigin("http://127.0.0.1:4568"))
                errors.Add("IsAllowedOrigin should reject port 4568");
            if (SyncHttpServer.IsAllowedOrigin("https://evil.example"))
                errors.Add("IsAllowedOrigin should reject external origin");
            if (SyncHttpServer.IsAllowedOrigin(""))
                errors.Add("IsAllowedOrigin should reject empty origin");
            if (!SyncHttpServer.IsHandshakeOriginAllowed("http://127.0.0.1:4567"))
                errors.Add("IsHandshakeOriginAllowed should allow 127.0.0.1:4567");
            if (!SyncHttpServer.IsHandshakeOriginAllowed("http://localhost:4567"))
                errors.Add("IsHandshakeOriginAllowed should allow localhost:4567");
            if (SyncHttpServer.IsHandshakeOriginAllowed(null))
                errors.Add("IsHandshakeOriginAllowed should reject null origin");
            if (SyncHttpServer.IsHandshakeOriginAllowed(""))
                errors.Add("IsHandshakeOriginAllowed should reject empty origin");
            if (SyncHttpServer.IsHandshakeOriginAllowed("https://evil.example"))
                errors.Add("IsHandshakeOriginAllowed should reject external origin");

            if (!BridgeHelper.ValidateTokensJson("{\"refresh_token\":\"rt_123\"}"))
                errors.Add("ValidateTokensJson valid token failed");
            if (BridgeHelper.ValidateTokensJson("{\"refresh_token\":\"   \"}"))
                errors.Add("ValidateTokensJson blank token should fail");
            if (BridgeHelper.ValidateTokensJson("{}"))
                errors.Add("ValidateTokensJson missing refresh_token should fail");
            if (BridgeHelper.ValidateTokensJson("not-json"))
                errors.Add("ValidateTokensJson invalid JSON should fail");

            // Drive Library helper checks (offline)
            if (!BridgeHelper.HasDriveFileScope("https://www.googleapis.com/auth/drive.appdata https://www.googleapis.com/auth/drive.file"))
                errors.Add("HasDriveFileScope should accept drive.file among multiple scopes");
            if (!BridgeHelper.HasDriveFileScope("https://www.googleapis.com/auth/DRIVE.FILE"))
                errors.Add("HasDriveFileScope should be case-insensitive");
            if (BridgeHelper.HasDriveFileScope("https://www.googleapis.com/auth/drive.appdata"))
                errors.Add("HasDriveFileScope should reject drive.appdata only");
            if (BridgeHelper.HasDriveFileScope("") || BridgeHelper.HasDriveFileScope(null))
                errors.Add("HasDriveFileScope should reject empty/null scope");

            if (DriveLibraryService.SanitizeDriveName("  ..Foo:Bar/Baz?*\"<>|..  ", 100) != "Foo_Bar_Baz______")
                errors.Add("SanitizeDriveName forbidden char / trim check failed: " + DriveLibraryService.SanitizeDriveName("  ..Foo:Bar/Baz?*\"<>|..  ", 100));
            if (DriveLibraryService.SanitizeDriveName("A\u0001\t\n   B", 100) != "A B")
                errors.Add("SanitizeDriveName control char / whitespace collapse check failed: " + DriveLibraryService.SanitizeDriveName("A\u0001\t\n   B", 100));
            if (DriveLibraryService.SanitizeDriveName("   ...   ", 100) != "Untitled")
                errors.Add("SanitizeDriveName blank fallback failed");
            if (DriveLibraryService.SanitizeDriveName("abcdefghij", 5) != "abcde")
                errors.Add("SanitizeDriveName truncation failed");
            if (DriveLibraryService.SanitizeDriveName("abc.def", 4) != "abc")
                errors.Add("SanitizeDriveName trailing dot after truncation failed");

            string expectedHashPrefix = "2cf24dba5fb0a30e26e83b2ac5b9e29e"; // sha256("hello")[:32]
            if (DriveLibraryService.ComputeChapterHash("hel", "lo") == expectedHashPrefix)
                errors.Add("ComputeChapterHash should not match without pipe separator");
            string expectedPipeHash;
            using (SHA256 sha = SHA256.Create())
            {
                byte[] hb = sha.ComputeHash(Encoding.UTF8.GetBytes("src|/manga|/ch1"));
                StringBuilder hsb = new StringBuilder(64);
                for (int i = 0; i < hb.Length; i++) hsb.Append(hb[i].ToString("x2"));
                expectedPipeHash = hsb.ToString().Substring(0, 32);
            }
            string actualPipeHash = DriveLibraryService.ComputeChapterHash("src|/manga", "/ch1");
            if (actualPipeHash != expectedPipeHash || actualPipeHash.Length != 32)
                errors.Add("ComputeChapterHash deterministic SHA-256 prefix check failed");

            string shortKey = "src|/manga/1";
            if (DriveLibraryService.ComputeMangaKeyProp(shortKey) != shortKey)
                errors.Add("ComputeMangaKeyProp should keep keys <= 90 UTF-8 bytes raw");
            string longKey = "src|/" + new string('a', 100);
            string longKeyProp = DriveLibraryService.ComputeMangaKeyProp(longKey);
            if (longKeyProp.Length != 32 || longKeyProp == longKey)
                errors.Add("ComputeMangaKeyProp should hash keys > 90 UTF-8 bytes to 32 hex chars");

            if (DriveLibraryService.NaturalCompare("1.jpg", "2.jpg") >= 0)
                errors.Add("NaturalCompare(1.jpg, 2.jpg) should be < 0");
            if (DriveLibraryService.NaturalCompare("2.jpg", "10.jpg") >= 0)
                errors.Add("NaturalCompare(2.jpg, 10.jpg) should be < 0");
            if (DriveLibraryService.NaturalCompare("Ch. 2.cbz", "Ch. 10.cbz") >= 0)
                errors.Add("NaturalCompare(Ch. 2.cbz, Ch. 10.cbz) should be < 0");
            if (DriveLibraryService.NaturalCompare("page_9999999999999999999991.png", "page_9999999999999999999992.png") >= 0)
                errors.Add("NaturalCompare huge integer comparison failed");
            if (DriveLibraryService.NaturalCompare("page_01.png", "page_01.png") != 0)
                errors.Add("NaturalCompare equal strings should return 0");

            if (!DriveLibraryService.IsValidDriveFileId("1AbCdEfGh_1234-5678"))
                errors.Add("IsValidDriveFileId should accept valid Drive ID");
            if (DriveLibraryService.IsValidDriveFileId("short"))
                errors.Add("IsValidDriveFileId should reject short ID");
            if (DriveLibraryService.IsValidDriveFileId(new string('a', 129)))
                errors.Add("IsValidDriveFileId should reject ID > 128 chars");
            if (DriveLibraryService.IsValidDriveFileId("../abcd1234"))
                errors.Add("IsValidDriveFileId should reject path traversal");
            if (DriveLibraryService.IsValidDriveFileId("abcd1234\n"))
                errors.Add("IsValidDriveFileId should reject trailing newline");
            if (DriveLibraryService.IsValidDriveFileId("abcd/1234"))
                errors.Add("IsValidDriveFileId should reject slash");
            if (DriveLibraryService.IsValidDriveFileId(""))
                errors.Add("IsValidDriveFileId should reject empty");

            if (!DriveLibraryService.IsImageEntryName("001.jpg") || !DriveLibraryService.IsImageEntryName("dir/002.WEBP"))
                errors.Add("IsImageEntryName should accept valid image entries");
            if (DriveLibraryService.IsImageEntryName("__MACOSX/._001.jpg") ||
                DriveLibraryService.IsImageEntryName("ComicInfo.xml") ||
                DriveLibraryService.IsImageEntryName("dir/"))
                errors.Add("IsImageEntryName should skip metadata and folders");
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

        private static readonly object LogLock = new object();

        public static void Log(string message)
        {
            if (string.IsNullOrEmpty(message)) return;
            try
            {
                lock (LogLock)
                {
                    string appDir = GetAppDir();
                    Directory.CreateDirectory(appDir);
                    string logPath = Path.Combine(appDir, "launcher.log");
                    if (File.Exists(logPath))
                    {
                        FileInfo fi = new FileInfo(logPath);
                        if (fi.Length > 1048576)
                        {
                            File.WriteAllText(logPath, "", new UTF8Encoding(false));
                        }
                    }
                    string line = DateTime.UtcNow.ToString("yyyy-MM-ddTHH:mm:ssZ") + " " + message + Environment.NewLine;
                    File.AppendAllText(logPath, line, new UTF8Encoding(false));
                }
            }
            catch { }
        }

        public static string GetTokensPath()
        {
            return Path.Combine(GetSyncStateDir(), "tokens.json");
        }

        public static string GetDriveCacheDir()
        {
            string local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            return Path.Combine(local, "TachiMeowmi", "drive-cache");
        }

        public static string GetDriveBackupsIndexPath()
        {
            return Path.Combine(GetSyncStateDir(), "drive_chapter_backups.json");
        }

        public static Dictionary<string, object> LoadTokensDict()
        {
            string path = GetTokensPath();
            if (!File.Exists(path)) return null;
            try
            {
                string raw = File.ReadAllText(path, Encoding.UTF8);
                if (string.IsNullOrWhiteSpace(raw)) return null;
                JavaScriptSerializer js = new JavaScriptSerializer();
                return js.Deserialize<Dictionary<string, object>>(raw);
            }
            catch
            {
                return null;
            }
        }

        public static bool HasDriveFileScope(string scope)
        {
            if (string.IsNullOrEmpty(scope)) return false;
            return scope.IndexOf("drive.file", StringComparison.OrdinalIgnoreCase) >= 0;
        }

        public static bool HasDriveFileScope()
        {
            Dictionary<string, object> tokens = LoadTokensDict();
            if (tokens == null || !tokens.ContainsKey("scope") || tokens["scope"] == null)
            {
                return false;
            }
            return HasDriveFileScope(Convert.ToString(tokens["scope"]));
        }

        public static void AtomicWriteText(string destPath, string content)
        {
            string parent = Path.GetDirectoryName(destPath);
            if (!string.IsNullOrEmpty(parent))
            {
                Directory.CreateDirectory(parent);
            }
            string tmpPath = destPath + ".tmp";
            File.WriteAllText(tmpPath, content, new UTF8Encoding(false));
            if (File.Exists(destPath))
            {
                try
                {
                    File.Replace(tmpPath, destPath, null);
                    return;
                }
                catch
                {
                    File.Delete(destPath);
                }
            }
            File.Move(tmpPath, destPath);
        }

        public static string GetSyncSnapshotPath()
        {
            return Path.Combine(GetSyncStateDir(), "sync_snapshot.json");
        }

        public static string GetLastSyncSummaryPath()
        {
            return Path.Combine(GetSyncStateDir(), "last_sync_summary.json");
        }

        public static bool ValidateTokensJson(string rawJson)
        {
            if (string.IsNullOrWhiteSpace(rawJson)) return false;
            try
            {
                JavaScriptSerializer js = new JavaScriptSerializer();
                Dictionary<string, object> parsed = js.Deserialize<Dictionary<string, object>>(rawJson);
                if (parsed == null || !parsed.ContainsKey("refresh_token") || parsed["refresh_token"] == null)
                {
                    return false;
                }
                string refreshToken = Convert.ToString(parsed["refresh_token"]).Trim();
                return refreshToken.Length > 0;
            }
            catch
            {
                return false;
            }
        }

        public static bool HasValidTokens()
        {
            string path = GetTokensPath();
            if (!File.Exists(path)) return false;
            try
            {
                string raw = File.ReadAllText(path, Encoding.UTF8);
                return ValidateTokensJson(raw);
            }
            catch
            {
                return false;
            }
        }

        public static Dictionary<string, object> LoadLastSyncSummary()
        {
            string path = GetLastSyncSummaryPath();
            if (!File.Exists(path)) return null;
            try
            {
                string raw = File.ReadAllText(path, Encoding.UTF8);
                if (string.IsNullOrWhiteSpace(raw)) return null;
                JavaScriptSerializer js = new JavaScriptSerializer();
                return js.Deserialize<Dictionary<string, object>>(raw);
            }
            catch
            {
                return null;
            }
        }

        public static void DeleteSyncStateForLogout()
        {
            string[] files = new string[]
            {
                GetTokensPath(),
                GetSyncSnapshotPath(),
                GetLastSyncSummaryPath()
            };
            for (int i = 0; i < files.Length; i++)
            {
                if (File.Exists(files[i]))
                {
                    File.Delete(files[i]);
                }
            }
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
            syncCfg["build"] = Program.AppBuild;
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
            cfg["backupDownloadedChapters"] = false;
            cfg["deleteDriveBackupOnLocalDelete"] = true;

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

        public static bool GetConfigBool(Dictionary<string, object> cfg, string key, bool defaultValue)
        {
            if (cfg == null || !cfg.ContainsKey(key) || cfg[key] == null)
            {
                return defaultValue;
            }
            object val = cfg[key];
            if (val is bool)
            {
                return (bool)val;
            }
            bool parsed;
            if (bool.TryParse(Convert.ToString(val), out parsed))
            {
                return parsed;
            }
            return defaultValue;
        }

        public static void SaveConfigDict(Dictionary<string, object> cfg)
        {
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
            if (!cfg.ContainsKey("backupDownloadedChapters"))
            {
                cfg["backupDownloadedChapters"] = false;
            }
            if (!cfg.ContainsKey("deleteDriveBackupOnLocalDelete"))
            {
                cfg["deleteDriveBackupOnLocalDelete"] = true;
            }

            JavaScriptSerializer js = new JavaScriptSerializer();
            AtomicWriteText(GetConfigPath(), js.Serialize(cfg));
        }

        public static void SaveSyncSettings(bool? backupDownloadedChapters, bool? deleteDriveBackupOnLocalDelete)
        {
            Dictionary<string, object> cfg = LoadConfig();
            if (backupDownloadedChapters.HasValue)
            {
                cfg["backupDownloadedChapters"] = backupDownloadedChapters.Value;
            }
            if (deleteDriveBackupOnLocalDelete.HasValue)
            {
                cfg["deleteDriveBackupOnLocalDelete"] = deleteDriveBackupOnLocalDelete.Value;
            }
            SaveConfigDict(cfg);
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

            SaveConfigDict(cfg);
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
        public string Code;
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
        private string lastError = "";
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
            bool signedIn = BridgeHelper.HasValidTokens();
            if (signedIn) return "Connected to Google Drive.";
            if (hasCreds) return "Credentials saved. Sign in to connect Google Drive.";
            return "Add Google Desktop credentials to enable Drive sync.";
        }

        public Dictionary<string, object> GetStatusSnapshot()
        {
            BridgeHelper.EnsureDefaultCredentialsInConfig();
            Dictionary<string, object> cfg = BridgeHelper.LoadConfig();
            lock (stateLock)
            {
                return BuildStatusSnapshotLocked(cfg);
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
                res.Code = "INVALID_CREDENTIALS";
                res.Error = "Please enter a valid Google Desktop Client ID.";
                lock (stateLock)
                {
                    lastError = res.Error;
                }
                res.Status = GetStatusSnapshot();
                return res;
            }

            try
            {
                BridgeHelper.SaveConfig(trimmedId, clientSecret);
                lock (stateLock)
                {
                    lastError = "";
                    statusText = BridgeHelper.HasValidTokens()
                        ? "Credentials updated. Connected to Google Drive."
                        : "Credentials saved. Sign in with Google to connect Drive.";
                }
                res.Ok = true;
                res.HttpStatus = 200;
                res.Code = null;
                res.Error = null;
                res.Status = GetStatusSnapshot();
                return res;
            }
            catch (Exception ex)
            {
                res.Ok = false;
                res.HttpStatus = 500;
                res.Code = "SAVE_CREDENTIALS_FAILED";
                res.Error = "Could not save credentials: " + ex.Message;
                lock (stateLock)
                {
                    lastError = res.Error;
                }
                res.Status = GetStatusSnapshot();
                return res;
            }
        }

        public SyncCommandResult Logout()
        {
            SyncCommandResult res = new SyncCommandResult();
            bool currentAuto;
            lock (stateLock)
            {
                if (isBusy)
                {
                    res.Ok = false;
                    res.HttpStatus = 409;
                    res.Code = "SYNC_BUSY";
                    res.Error = "Cannot sign out while a sync operation is running.";
                    res.Status = GetStatusSnapshotLocked();
                    return res;
                }
                currentAuto = autoSync;
            }

            try
            {
                BridgeHelper.DeleteSyncStateForLogout();
                BridgeHelper.SaveLauncherState(currentAuto, "");
                lock (stateLock)
                {
                    lastSyncedAt = "";
                    lastError = "";
                    statusText = BuildIdleStatusText();
                }
                res.Ok = true;
                res.HttpStatus = 200;
                res.Code = null;
                res.Error = null;
                res.Status = GetStatusSnapshot();
                return res;
            }
            catch (Exception ex)
            {
                res.Ok = false;
                res.HttpStatus = 500;
                res.Code = "LOGOUT_FAILED";
                res.Error = "Could not sign out: " + ex.Message;
                lock (stateLock)
                {
                    lastError = res.Error;
                }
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

        public SyncCommandResult UpdateSyncSettings(bool? backupDownloadedChapters, bool? deleteDriveBackupOnLocalDelete)
        {
            SyncCommandResult res = new SyncCommandResult();
            try
            {
                BridgeHelper.SaveSyncSettings(backupDownloadedChapters, deleteDriveBackupOnLocalDelete);
                res.Ok = true;
                res.HttpStatus = 200;
                res.Status = GetStatusSnapshot();
                return res;
            }
            catch (Exception ex)
            {
                res.Ok = false;
                res.HttpStatus = 500;
                res.Code = "SAVE_SETTINGS_FAILED";
                res.Error = "Could not save sync settings: " + ex.Message;
                res.Status = GetStatusSnapshot();
                return res;
            }
        }

        public SyncCommandResult RunDriveBackupChapter(int chapterId)
        {
            SyncCommandResult res = new SyncCommandResult();
            if (chapterId <= 0)
            {
                res.Ok = false;
                res.HttpStatus = 400;
                res.Code = "INVALID_CHAPTER_ID";
                res.Error = "Invalid chapterId.";
                res.Summary = "";
                res.Status = GetStatusSnapshot();
                return res;
            }
            if (!BridgeHelper.HasValidTokens())
            {
                res.Ok = false;
                res.HttpStatus = 400;
                res.Code = "NOT_SIGNED_IN";
                res.Error = "Sign in with Google first.";
                res.Summary = "";
                res.Status = GetStatusSnapshot();
                return res;
            }
            if (!BridgeHelper.HasDriveFileScope())
            {
                res.Ok = false;
                res.HttpStatus = 403;
                res.Code = "MISSING_DRIVE_SCOPE";
                res.Error = "Sign in again to grant Google Drive file access for chapter backups.";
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
                    res.Code = "SYNC_BUSY";
                    res.Error = "Another sync operation is already running.";
                    res.Summary = "";
                    res.Status = GetStatusSnapshotLocked();
                    return res;
                }
                isBusy = true;
                lastError = "";
                statusText = "Backing up chapter to Google Drive...";
            }

            try
            {
                BridgeHelper.ExtractBridgeResources();
                string pythonExe = EnsurePythonEmbeddedOrSystem();
                string entry = Path.Combine(BridgeHelper.GetBridgeDir(), "tachimeowmi_sync_bridge.py");

                ProcessStartInfo psi = new ProcessStartInfo();
                psi.FileName = pythonExe;
                psi.Arguments = "\"" + entry + "\" backup-chapter --chapter-id " + chapterId.ToString(CultureInfo.InvariantCulture);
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

                    if (!p.WaitForExit(180000))
                    {
                        try { p.Kill(); } catch { }
                        throw new TimeoutException("Chapter backup timed out. Please try again.");
                    }
                    p.WaitForExit();

                    string summary = PickLastMeaningfulLine(stdout.ToString());
                    string errText = PickLastMeaningfulLine(stderr.ToString());
                    if (p.ExitCode != 0)
                    {
                        string msg = !string.IsNullOrEmpty(errText) ? errText :
                            (!string.IsNullOrEmpty(summary) ? summary : "Chapter backup failed.");
                        throw new InvalidOperationException(msg);
                    }

                    string okSummary = !string.IsNullOrEmpty(summary) ? summary : "Chapter backed up to Google Drive.";
                    lock (stateLock)
                    {
                        lastError = "";
                        statusText = okSummary;
                    }
                    res.Ok = true;
                    res.HttpStatus = 200;
                    res.Summary = okSummary;
                }
            }
            catch (Exception ex)
            {
                BridgeHelper.Log("Drive chapter backup failed for chapter " + chapterId + ": " + ex.Message);
                lock (stateLock)
                {
                    lastError = ex.Message;
                    statusText = ex.Message;
                }
                res.Ok = false;
                res.HttpStatus = 500;
                res.Code = "BACKUP_FAILED";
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
                    res.Code = "MISSING_CREDENTIALS";
                    res.Error = "Save your Google Desktop credentials first.";
                    res.Summary = "";
                    lock (stateLock)
                    {
                        lastError = res.Error;
                    }
                    res.Status = GetStatusSnapshot();
                    return res;
                }
            }
            else if (string.Equals(command, "sync", StringComparison.Ordinal))
            {
                if (!BridgeHelper.HasValidTokens())
                {
                    res.Ok = false;
                    res.HttpStatus = 400;
                    res.Code = "NOT_SIGNED_IN";
                    res.Error = "Sign in with Google first.";
                    res.Summary = "";
                    lock (stateLock)
                    {
                        lastError = res.Error;
                    }
                    res.Status = GetStatusSnapshot();
                    return res;
                }
            }
            else
            {
                res.Ok = false;
                res.HttpStatus = 400;
                res.Code = "INVALID_COMMAND";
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
                    res.Code = "SYNC_BUSY";
                    res.Error = "Another sync operation is already running.";
                    res.Summary = "";
                    res.Status = GetStatusSnapshotLocked();
                    return res;
                }
                isBusy = true;
                lastError = "";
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
                        lastError = "";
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
                    res.Code = null;
                    res.Error = null;
                    res.Summary = okSummary;
                }
            }
            catch (Exception ex)
            {
                BridgeHelper.Log("Sync command '" + command + "' failed: " + ex.Message);
                lock (stateLock)
                {
                    lastError = ex.Message;
                    statusText = ex.Message;
                }
                res.Ok = false;
                res.HttpStatus = 500;
                res.Code = "SYNC_FAILED";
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
            return BuildStatusSnapshotLocked(cfg);
        }

        private Dictionary<string, object> BuildStatusSnapshotLocked(Dictionary<string, object> cfg)
        {
            Dictionary<string, object> status = new Dictionary<string, object>();
            status["available"] = true;
            status["hasCredentials"] = BridgeHelper.HasValidClientId(cfg);
            status["usingBuiltInCredentials"] = BridgeHelper.IsUsingBuiltInCredentials(cfg);
            status["isSignedIn"] = BridgeHelper.HasValidTokens();
            status["hasDriveFileScope"] = BridgeHelper.HasDriveFileScope();
            status["backupDownloadedChapters"] = BridgeHelper.GetConfigBool(cfg, "backupDownloadedChapters", false);
            status["deleteDriveBackupOnLocalDelete"] = BridgeHelper.GetConfigBool(cfg, "deleteDriveBackupOnLocalDelete", true);
            status["autoSync"] = autoSync;
            status["isBusy"] = isBusy;
            status["statusText"] = statusText ?? "";
            status["lastSyncedAt"] = lastSyncedAt ?? "";
            status["clientIdMasked"] = BridgeHelper.MaskClientId(cfg);
            status["lastError"] = lastError ?? "";
            status["summary"] = BridgeHelper.LoadLastSyncSummary();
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
            if (!BridgeHelper.HasValidTokens()) return;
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

    class RemoteWindowsRelease
    {
        public string Version;
        public int Build;
        public string ReleaseNotes;
        public string AssetName;
        public long SizeBytes;
        public string Sha256;
        public string DriveWindowsFileId;
        public string DownloadUrl;
        public string FallbackDownloadUrl;
        public bool FromManifest;
    }

    class UpdateFetchResult
    {
        public string Kind; // "found", "not_found", "http_error", "invalid", "network_error"
        public int HttpStatus;
        public string Source;
        public string Error;
        public RemoteWindowsRelease Release;
    }

    static class UpdateHelper
    {
        public const string GithubOwner = "larxe1";
        public const string GithubRepo = "TachiMeowmi";
        public const string DefaultAssetName = "TachiMeowmi.exe";
        public const string DriveVersionJsonFileId = "1mb-ZMbRAxcFbGnsjV5kOXiW1695soxam";
        public const string DriveWindowsExeFileId = "1MH1-hDs30bR5xweHm5WUt0lownbTJSh5";
        public const string DriveVersionJsonUrl =
            "https://drive.usercontent.google.com/download?id=1mb-ZMbRAxcFbGnsjV5kOXiW1695soxam&export=download&confirm=t";
        private const int MaxRedirects = 10;
        private const int MaxManifestBytes = 2 * 1024 * 1024;

        public static string BuildDriveDownloadUrl(string fileId)
        {
            return "https://drive.usercontent.google.com/download?id=" + fileId + "&export=download&confirm=t";
        }

        public static List<string> BuildCandidateDownloadUrls(RemoteWindowsRelease rel)
        {
            List<string> urls = new List<string>();
            if (rel == null) return urls;
            string primary = rel.DownloadUrl != null ? rel.DownloadUrl.Trim() : "";
            string fallback = rel.FallbackDownloadUrl != null ? rel.FallbackDownloadUrl.Trim() : "";
            if (primary.Length > 0 && IsHttpsUrl(primary))
            {
                urls.Add(primary);
            }
            if (fallback.Length > 0 &&
                IsHttpsUrl(fallback) &&
                !string.Equals(fallback, primary, StringComparison.OrdinalIgnoreCase))
            {
                urls.Add(fallback);
            }
            return urls;
        }

        public static long GetUnixTimeMs()
        {
            DateTime epoch = new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc);
            return (long)(DateTime.UtcNow - epoch).TotalMilliseconds;
        }

        public static int CompareSemver(string a, string b)
        {
            int[] pa = ParseSemverParts(a);
            int[] pb = ParseSemverParts(b);
            int maxLen = Math.Max(pa.Length, pb.Length);
            for (int i = 0; i < maxLen; i++)
            {
                int va = i < pa.Length ? pa[i] : 0;
                int vb = i < pb.Length ? pb[i] : 0;
                if (va != vb) return va.CompareTo(vb);
            }
            return 0;
        }

        private static int[] ParseSemverParts(string version)
        {
            if (string.IsNullOrWhiteSpace(version)) return new int[] { 0 };
            string clean = version.Trim();
            if (clean.StartsWith("v", StringComparison.OrdinalIgnoreCase))
            {
                clean = clean.Substring(1);
            }
            int dashIdx = clean.IndexOf('-');
            if (dashIdx >= 0) clean = clean.Substring(0, dashIdx);
            int plusIdx = clean.IndexOf('+');
            if (plusIdx >= 0) clean = clean.Substring(0, plusIdx);

            string[] segments = clean.Split('.');
            int[] parts = new int[segments.Length];
            for (int i = 0; i < segments.Length; i++)
            {
                int val;
                if (!int.TryParse(segments[i].Trim(), out val))
                {
                    val = 0;
                }
                parts[i] = val;
            }
            return parts;
        }

        public static bool IsNewerRelease(int remoteBuild, string remoteVersion, int currentBuild, string currentVersion)
        {
            return remoteBuild > currentBuild ||
                (remoteBuild == currentBuild && CompareSemver(remoteVersion, currentVersion) > 0) ||
                (remoteBuild <= 0 && CompareSemver(remoteVersion, currentVersion) > 0);
        }

        public static bool IsValidAssetName(string assetName)
        {
            if (string.IsNullOrWhiteSpace(assetName)) return false;
            string name = assetName.Trim();
            if (name.IndexOf(' ') >= 0) return false;
            if (name.IndexOf("..", StringComparison.Ordinal) >= 0) return false;
            if (name.IndexOf('/') >= 0 || name.IndexOf('\\') >= 0) return false;
            if (!name.EndsWith(".exe", StringComparison.OrdinalIgnoreCase)) return false;
            return true;
        }

        public static bool IsValidSha256Hex(string value)
        {
            if (string.IsNullOrEmpty(value) || value.Length != 64) return false;
            for (int i = 0; i < value.Length; i++)
            {
                char c = value[i];
                bool ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
                if (!ok) return false;
            }
            return true;
        }

        public static RemoteWindowsRelease ParseVersionJson(string body)
        {
            return ParseVersionJson(body, false);
        }

        public static RemoteWindowsRelease ParseVersionJson(string body, bool fromGoogleDrive)
        {
            if (string.IsNullOrWhiteSpace(body)) return null;
            if (body.TrimStart().StartsWith("<", StringComparison.Ordinal)) return null;

            Dictionary<string, object> root;
            try
            {
                JavaScriptSerializer js = new JavaScriptSerializer();
                root = js.Deserialize<Dictionary<string, object>>(body);
            }
            catch
            {
                return null;
            }
            if (root == null) return null;

            string rawVersion = GetString(root, "version");
            if (string.IsNullOrWhiteSpace(rawVersion)) return null;
            string version = rawVersion.Trim();
            if (version.StartsWith("v", StringComparison.OrdinalIgnoreCase))
            {
                version = version.Substring(1).Trim();
            }
            if (version.Length == 0) return null;

            int build = GetInt(root, "build", int.MinValue);
            if (build == int.MinValue)
            {
                build = GetInt(root, "versionCode", 0);
            }
            if (build < 0) build = 0;

            string notes = GetString(root, "releaseNotes").Trim();
            string assetName = GetString(root, "windowsAssetName").Trim();
            if (assetName.Length == 0)
            {
                assetName = DefaultAssetName;
            }
            if (!IsValidAssetName(assetName)) return null;

            long sizeBytes = GetLong(root, "windowsSizeBytes", 0);
            if (sizeBytes < 0) sizeBytes = 0;

            string sha256 = GetString(root, "windowsSha256").Trim().ToLowerInvariant();
            if (sha256.Length > 0 && !IsValidSha256Hex(sha256))
            {
                return null;
            }

            string driveWindowsFileId = GetString(root, "driveWindowsFileId").Trim();
            if (driveWindowsFileId.Length > 0 && !DriveLibraryService.IsValidDriveFileId(driveWindowsFileId))
            {
                return null;
            }

            string githubDownloadUrl = GetString(root, "windowsDownloadUrl").Trim();
            if (githubDownloadUrl.Length == 0)
            {
                githubDownloadUrl = "https://github.com/" + GithubOwner + "/" + GithubRepo +
                    "/releases/download/v" + version + "/" + assetName;
            }
            if (!IsHttpsUrl(githubDownloadUrl)) return null;

            string primaryDownloadUrl;
            string fallbackDownloadUrl;
            if (driveWindowsFileId.Length > 0)
            {
                primaryDownloadUrl = BuildDriveDownloadUrl(driveWindowsFileId);
                fallbackDownloadUrl = githubDownloadUrl;
            }
            else if (fromGoogleDrive)
            {
                driveWindowsFileId = DriveWindowsExeFileId;
                primaryDownloadUrl = BuildDriveDownloadUrl(driveWindowsFileId);
                fallbackDownloadUrl = githubDownloadUrl;
            }
            else
            {
                primaryDownloadUrl = githubDownloadUrl;
                fallbackDownloadUrl = BuildDriveDownloadUrl(DriveWindowsExeFileId);
            }
            if (!IsHttpsUrl(primaryDownloadUrl) || !IsHttpsUrl(fallbackDownloadUrl)) return null;

            RemoteWindowsRelease rel = new RemoteWindowsRelease();
            rel.Version = version;
            rel.Build = build;
            rel.ReleaseNotes = notes;
            rel.AssetName = assetName;
            rel.SizeBytes = sizeBytes;
            rel.Sha256 = sha256;
            rel.DriveWindowsFileId = driveWindowsFileId;
            rel.DownloadUrl = primaryDownloadUrl;
            rel.FallbackDownloadUrl = fallbackDownloadUrl;
            rel.FromManifest = true;
            return rel;
        }

        public static RemoteWindowsRelease ParseLatestReleaseApi(string body)
        {
            if (string.IsNullOrWhiteSpace(body)) return null;
            if (body.TrimStart().StartsWith("<", StringComparison.Ordinal)) return null;

            Dictionary<string, object> root;
            try
            {
                JavaScriptSerializer js = new JavaScriptSerializer();
                root = js.Deserialize<Dictionary<string, object>>(body);
            }
            catch
            {
                return null;
            }
            if (root == null) return null;

            string tag = GetString(root, "tag_name").Trim();
            if (tag.Length == 0) return null;
            string version = tag;
            if (version.StartsWith("v", StringComparison.OrdinalIgnoreCase))
            {
                version = version.Substring(1).Trim();
            }
            if (version.Length == 0) return null;

            string notes = GetString(root, "body").Trim();
            if (!root.ContainsKey("assets") || root["assets"] == null) return null;
            object[] assets = root["assets"] as object[];
            if (assets == null)
            {
                System.Collections.ArrayList list = root["assets"] as System.Collections.ArrayList;
                if (list != null) assets = list.ToArray();
            }
            if (assets == null) return null;

            for (int i = 0; i < assets.Length; i++)
            {
                Dictionary<string, object> asset = assets[i] as Dictionary<string, object>;
                if (asset == null) continue;
                string name = GetString(asset, "name").Trim();
                if (!string.Equals(name, DefaultAssetName, StringComparison.OrdinalIgnoreCase)) continue;
                if (!IsValidAssetName(name)) return null;

                long sizeBytes = GetLong(asset, "size", 0);
                if (sizeBytes < 0) sizeBytes = 0;

                string digest = GetString(asset, "digest").Trim().ToLowerInvariant();
                string sha256 = "";
                if (digest.StartsWith("sha256:", StringComparison.OrdinalIgnoreCase))
                {
                    string candidate = digest.Substring(7).Trim();
                    if (IsValidSha256Hex(candidate))
                    {
                        sha256 = candidate;
                    }
                }

                string downloadUrl = GetString(asset, "browser_download_url").Trim();
                if (downloadUrl.Length == 0)
                {
                    downloadUrl = "https://github.com/" + GithubOwner + "/" + GithubRepo +
                        "/releases/download/" + tag + "/" + name;
                }
                if (!IsHttpsUrl(downloadUrl)) return null;

                RemoteWindowsRelease rel = new RemoteWindowsRelease();
                rel.Version = version;
                rel.Build = 0;
                rel.ReleaseNotes = notes;
                rel.AssetName = name;
                rel.SizeBytes = sizeBytes;
                rel.Sha256 = sha256;
                rel.DownloadUrl = downloadUrl;
                rel.FallbackDownloadUrl = BuildDriveDownloadUrl(DriveWindowsExeFileId);
                rel.DriveWindowsFileId = "";
                rel.FromManifest = false;
                return rel;
            }
            return null;
        }

        public static bool IsHttpsUrl(string url)
        {
            Uri uri;
            if (!Uri.TryCreate(url, UriKind.Absolute, out uri)) return false;
            return string.Equals(uri.Scheme, "https", StringComparison.OrdinalIgnoreCase);
        }

        public static HttpWebResponse GetHttpsWithRedirects(string url, string acceptHeader, int timeoutMs)
        {
            string currentUrl = url;
            for (int hop = 0; hop <= MaxRedirects; hop++)
            {
                if (!IsHttpsUrl(currentUrl))
                {
                    throw new InvalidOperationException("Refused non-HTTPS URL during update request.");
                }

                HttpWebRequest req = (HttpWebRequest)WebRequest.Create(currentUrl);
                req.Method = "GET";
                req.AllowAutoRedirect = false;
                req.UserAgent = "TachiMeowmi-Windows-Launcher/" + Program.AppVersion;
                req.Timeout = timeoutMs;
                req.ReadWriteTimeout = timeoutMs;
                req.Headers["Cache-Control"] = "no-cache";
                req.Headers["Pragma"] = "no-cache";
                if (!string.IsNullOrEmpty(acceptHeader))
                {
                    req.Accept = acceptHeader;
                }

                HttpWebResponse resp = null;
                try
                {
                    resp = (HttpWebResponse)req.GetResponse();
                }
                catch (WebException wex)
                {
                    resp = wex.Response as HttpWebResponse;
                    if (resp == null) throw;
                }

                int code = (int)resp.StatusCode;
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308)
                {
                    string location = resp.Headers["Location"];
                    resp.Close();
                    if (string.IsNullOrWhiteSpace(location))
                    {
                        throw new InvalidOperationException("Redirect response missing Location header.");
                    }
                    Uri baseUri = new Uri(currentUrl);
                    Uri nextUri = new Uri(baseUri, location.Trim());
                    currentUrl = nextUri.AbsoluteUri;
                    if (!IsHttpsUrl(currentUrl))
                    {
                        throw new InvalidOperationException("Refused non-HTTPS redirect (" + nextUri.Scheme + ").");
                    }
                    continue;
                }

                return resp;
            }
            throw new InvalidOperationException("Too many redirects while checking for updates.");
        }

        public static UpdateFetchResult CheckFeeds()
        {
            string driveUrl = DriveVersionJsonUrl + "&t=" + GetUnixTimeMs();
            UpdateFetchResult driveResult = FetchManifest(driveUrl, "Google Drive version.json", true);
            if (driveResult.Kind == "found")
            {
                return driveResult;
            }

            string githubManifestUrl = "https://github.com/" + GithubOwner + "/" + GithubRepo +
                "/releases/latest/download/version.json?t=" + GetUnixTimeMs();
            UpdateFetchResult cdnResult = FetchManifest(githubManifestUrl, "version.json", false);
            if (cdnResult.Kind == "found")
            {
                return cdnResult;
            }

            bool shouldTryApi = cdnResult.Kind == "not_found" ||
                                cdnResult.Kind == "network_error" ||
                                cdnResult.Kind == "invalid" ||
                                (cdnResult.Kind == "http_error" &&
                                 (cdnResult.HttpStatus == 403 ||
                                  (cdnResult.HttpStatus >= 500 && cdnResult.HttpStatus <= 599)));
            if (shouldTryApi)
            {
                UpdateFetchResult apiResult = FetchGithubApi();
                if (apiResult.Kind == "found")
                {
                    return apiResult;
                }
                if (apiResult.Kind != "not_found")
                {
                    return apiResult;
                }
            }

            if (cdnResult.Kind != "not_found")
            {
                return cdnResult;
            }
            return driveResult;
        }

        private static UpdateFetchResult FetchManifest(string url, string sourceLabel, bool fromGoogleDrive)
        {
            UpdateFetchResult res = new UpdateFetchResult();
            res.Source = sourceLabel;
            try
            {
                using (HttpWebResponse resp = GetHttpsWithRedirects(url, "application/json", 15000))
                {
                    int code = (int)resp.StatusCode;
                    if (code == 404)
                    {
                        res.Kind = "not_found";
                        res.HttpStatus = 404;
                        res.Error = "Could not find " + sourceLabel + " (HTTP 404).";
                        return res;
                    }
                    if (code < 200 || code >= 300)
                    {
                        res.Kind = "http_error";
                        res.HttpStatus = code;
                        res.Error = FormatHttpError(code, sourceLabel);
                        return res;
                    }
                    string body = ReadResponseStringLimited(resp, MaxManifestBytes);
                    RemoteWindowsRelease parsed = ParseVersionJson(body, fromGoogleDrive);
                    if (parsed == null)
                    {
                        res.Kind = "invalid";
                        res.HttpStatus = code;
                        res.Error = "Invalid release metadata from " + sourceLabel + ".";
                        return res;
                    }
                    res.Kind = "found";
                    res.HttpStatus = code;
                    res.Release = parsed;
                    return res;
                }
            }
            catch (Exception ex)
            {
                res.Kind = "network_error";
                res.Error = ex.Message;
                return res;
            }
        }

        private static UpdateFetchResult FetchGithubApi()
        {
            string url = "https://api.github.com/repos/" + GithubOwner + "/" + GithubRepo + "/releases/latest";
            UpdateFetchResult res = new UpdateFetchResult();
            res.Source = "GitHub API";
            try
            {
                using (HttpWebResponse resp = GetHttpsWithRedirects(url, "application/vnd.github+json", 15000))
                {
                    int code = (int)resp.StatusCode;
                    if (code == 404)
                    {
                        res.Kind = "not_found";
                        res.HttpStatus = 404;
                        res.Error = "No published release found.";
                        return res;
                    }
                    if (code < 200 || code >= 300)
                    {
                        res.Kind = "http_error";
                        res.HttpStatus = code;
                        res.Error = FormatHttpError(code, "GitHub API");
                        return res;
                    }
                    string body = ReadResponseStringLimited(resp, MaxManifestBytes);
                    RemoteWindowsRelease parsed = ParseLatestReleaseApi(body);
                    if (parsed == null)
                    {
                        res.Kind = "invalid";
                        res.HttpStatus = code;
                        res.Error = "Invalid release metadata from GitHub API.";
                        return res;
                    }
                    res.Kind = "found";
                    res.HttpStatus = code;
                    res.Release = parsed;
                    return res;
                }
            }
            catch (Exception ex)
            {
                res.Kind = "network_error";
                res.Error = ex.Message;
                return res;
            }
        }

        private static string FormatHttpError(int code, string source)
        {
            if (code == 403)
            {
                return source.IndexOf("Drive", StringComparison.OrdinalIgnoreCase) >= 0
                    ? "Google Drive access denied (HTTP 403)."
                    : "GitHub rate limit exceeded (HTTP 403).";
            }
            if (code == 404) return "Could not find " + source + " (HTTP 404).";
            if (code >= 500 && code <= 599) return "Server error checking updates (HTTP " + code + ").";
            return "Update check failed (HTTP " + code + ").";
        }

        private static string ReadResponseStringLimited(HttpWebResponse resp, int maxBytes)
        {
            using (Stream input = resp.GetResponseStream())
            using (MemoryStream ms = new MemoryStream())
            {
                byte[] buffer = new byte[8192];
                int total = 0;
                int read;
                while ((read = input.Read(buffer, 0, buffer.Length)) > 0)
                {
                    total += read;
                    if (total > maxBytes)
                    {
                        throw new InvalidOperationException("Update manifest exceeded maximum allowed size.");
                    }
                    ms.Write(buffer, 0, read);
                }
                return Encoding.UTF8.GetString(ms.ToArray());
            }
        }

        public static bool HasPeHeader(string filePath)
        {
            try
            {
                using (FileStream fs = new FileStream(filePath, FileMode.Open, FileAccess.Read, FileShare.Read))
                {
                    if (fs.Length < 2) return false;
                    int b0 = fs.ReadByte();
                    int b1 = fs.ReadByte();
                    return b0 == 0x4D && b1 == 0x5A;
                }
            }
            catch
            {
                return false;
            }
        }

        public static void WaitForPreviousProcess(int pid, int timeoutMs)
        {
            if (pid <= 0) return;
            try
            {
                using (Process prev = Process.GetProcessById(pid))
                {
                    prev.WaitForExit(timeoutMs);
                }
            }
            catch
            {
                // Already exited or inaccessible.
            }
        }

        public static void CleanupUpdateArtifacts(string exePath, bool retryOld)
        {
            if (string.IsNullOrWhiteSpace(exePath)) return;
            string[] candidates = new string[]
            {
                exePath + ".old",
                exePath + ".part",
                exePath + ".new"
            };
            int attempts = retryOld ? 8 : 1;
            for (int i = 0; i < candidates.Length; i++)
            {
                string path = candidates[i];
                for (int a = 0; a < attempts; a++)
                {
                    if (!File.Exists(path)) break;
                    try
                    {
                        File.Delete(path);
                        break;
                    }
                    catch
                    {
                        if (a + 1 < attempts)
                        {
                            Thread.Sleep(250);
                        }
                    }
                }
            }
        }

        private static string GetString(Dictionary<string, object> dict, string key)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return "";
            return Convert.ToString(dict[key]);
        }

        private static int GetInt(Dictionary<string, object> dict, string key, int defaultValue)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return defaultValue;
            int val;
            if (int.TryParse(Convert.ToString(dict[key]), out val))
            {
                return val;
            }
            return defaultValue;
        }

        private static long GetLong(Dictionary<string, object> dict, string key, long defaultValue)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return defaultValue;
            long val;
            if (long.TryParse(Convert.ToString(dict[key]), out val))
            {
                return val;
            }
            return defaultValue;
        }
    }

    class AppUpdateService : IDisposable
    {
        private readonly object stateLock = new object();
        private readonly string exePath;
        private readonly Action<string> onRestartRequested;

        private string state = "idle";
        private string latestVersion = "";
        private int latestBuild = 0;
        private string releaseNotes = "";
        private double downloadProgress = -1;
        private long downloadedBytes = 0;
        private long totalBytes = 0;
        private string statusText = "Up to date check not run yet.";
        private string error = "";
        private string checkedAt = "";
        private RemoteWindowsRelease pendingRelease;
        private CancellationTokenSource activeCts;
        private bool disposed;

        public event Action<Dictionary<string, object>> StatusChanged;

        public AppUpdateService(string exePath, Action<string> onRestartRequested)
        {
            this.exePath = exePath;
            this.onRestartRequested = onRestartRequested;
        }

        public Dictionary<string, object> GetStatusSnapshot()
        {
            lock (stateLock)
            {
                return BuildSnapshotLocked();
            }
        }

        private Dictionary<string, object> BuildSnapshotLocked()
        {
            Dictionary<string, object> snap = new Dictionary<string, object>();
            snap["available"] = true;
            snap["currentVersion"] = Program.AppVersion;
            snap["currentBuild"] = Program.AppBuild;
            snap["state"] = state;
            snap["latestVersion"] = latestVersion ?? "";
            snap["latestBuild"] = latestBuild;
            snap["releaseNotes"] = releaseNotes ?? "";
            snap["downloadProgress"] = downloadProgress;
            snap["downloadedBytes"] = downloadedBytes;
            snap["totalBytes"] = totalBytes;
            snap["statusText"] = statusText ?? "";
            snap["error"] = error ?? "";
            snap["checkedAt"] = checkedAt ?? "";
            return snap;
        }

        private void RaiseStatusChanged()
        {
            Action<Dictionary<string, object>> handler = StatusChanged;
            if (handler != null)
            {
                try
                {
                    handler(GetStatusSnapshot());
                }
                catch { }
            }
        }

        public Dictionary<string, object> CheckForUpdates()
        {
            lock (stateLock)
            {
                if (disposed || state == "checking" || state == "downloading" ||
                    state == "verifying" || state == "installing" || state == "restarting")
                {
                    return BuildSnapshotLocked();
                }
                state = "checking";
                error = "";
                downloadProgress = -1;
                downloadedBytes = 0;
                totalBytes = 0;
                statusText = "Checking for updates...";
            }
            RaiseStatusChanged();

            UpdateFetchResult fetch = UpdateHelper.CheckFeeds();
            string nowIso = DateTime.UtcNow.ToString("yyyy-MM-ddTHH:mm:ssZ");

            lock (stateLock)
            {
                checkedAt = nowIso;
                if (fetch.Kind == "found" && fetch.Release != null)
                {
                    RemoteWindowsRelease rel = fetch.Release;
                    bool isNewer = UpdateHelper.IsNewerRelease(
                        rel.Build, rel.Version, Program.AppBuild, Program.AppVersion);
                    latestVersion = rel.Version;
                    latestBuild = rel.Build;
                    releaseNotes = rel.ReleaseNotes ?? "";
                    totalBytes = rel.SizeBytes;
                    if (isNewer)
                    {
                        pendingRelease = rel;
                        state = "available";
                        error = "";
                        statusText = "TachiMeowmi v" + rel.Version + " is available.";
                    }
                    else
                    {
                        pendingRelease = null;
                        state = "up_to_date";
                        error = "";
                        statusText = "You're up to date (v" + Program.AppVersion + ").";
                    }
                }
                else if (fetch.Kind == "not_found")
                {
                    pendingRelease = null;
                    state = "up_to_date";
                    error = "";
                    statusText = "No newer release published yet.";
                }
                else
                {
                    pendingRelease = null;
                    state = "error";
                    error = !string.IsNullOrEmpty(fetch.Error) ? fetch.Error : "Update check failed.";
                    statusText = error;
                }
            }

            RaiseStatusChanged();
            return GetStatusSnapshot();
        }

        public bool StartInstall(out string code, out string errMsg)
        {
            RemoteWindowsRelease rel;
            CancellationTokenSource cts;
            lock (stateLock)
            {
                if (disposed)
                {
                    code = "SHUTTING_DOWN";
                    errMsg = "Launcher is shutting down.";
                    return false;
                }
                if (state == "downloading" || state == "verifying" ||
                    state == "installing" || state == "restarting")
                {
                    code = "UPDATE_BUSY";
                    errMsg = "An update is already in progress.";
                    return false;
                }
                if (pendingRelease == null || state != "available")
                {
                    code = "NO_UPDATE";
                    errMsg = "No update is currently available to install.";
                    return false;
                }

                rel = pendingRelease;
                if (rel.FromManifest && string.IsNullOrEmpty(rel.Sha256))
                {
                    state = "error";
                    error = "Release manifest is missing required SHA-256 checksum.";
                    statusText = error;
                    code = "MISSING_CHECKSUM";
                    errMsg = error;
                    RaiseStatusChanged();
                    return false;
                }

                cts = new CancellationTokenSource();
                activeCts = cts;
                state = "downloading";
                error = "";
                downloadedBytes = 0;
                totalBytes = rel.SizeBytes > 0 ? rel.SizeBytes : 0;
                downloadProgress = rel.SizeBytes > 0 ? 0.0 : -1.0;
                statusText = "Downloading v" + rel.Version + "...";
            }

            code = null;
            errMsg = null;
            RaiseStatusChanged();

            ThreadPool.QueueUserWorkItem(delegate
            {
                RunInstallWorker(rel, cts);
            });
            return true;
        }

        public Dictionary<string, object> CancelInstall()
        {
            CancellationTokenSource toCancel = null;
            lock (stateLock)
            {
                if (activeCts != null && (state == "downloading" || state == "verifying"))
                {
                    toCancel = activeCts;
                    statusText = "Canceling update...";
                }
            }
            if (toCancel != null)
            {
                try { toCancel.Cancel(); } catch { }
            }
            return GetStatusSnapshot();
        }

        private void RunInstallWorker(RemoteWindowsRelease rel, CancellationTokenSource cts)
        {
            string partPath = exePath + ".part";
            string newPath = exePath + ".new";
            string oldPath = exePath + ".old";
            bool movedOld = false;
            bool restarted = false;

            try
            {
                if (!UpdateHelper.IsHttpsUrl(rel.DownloadUrl))
                {
                    throw new InvalidOperationException("Only HTTPS update downloads are allowed.");
                }
                if (rel.FromManifest && string.IsNullOrEmpty(rel.Sha256))
                {
                    throw new InvalidOperationException("Release manifest is missing required SHA-256 checksum.");
                }

                List<string> candidateUrls = UpdateHelper.BuildCandidateDownloadUrls(rel);
                if (candidateUrls.Count == 0)
                {
                    throw new InvalidOperationException("Only HTTPS update downloads are allowed.");
                }

                Exception lastDownloadError = null;
                bool downloadedAndVerified = false;
                for (int attempt = 0; attempt < candidateUrls.Count; attempt++)
                {
                    string candidateUrl = candidateUrls[attempt];
                    if (File.Exists(partPath))
                    {
                        try { File.Delete(partPath); } catch { }
                    }

                    if (attempt > 0)
                    {
                        lock (stateLock)
                        {
                            state = "downloading";
                            downloadedBytes = 0;
                            totalBytes = rel.SizeBytes > 0 ? rel.SizeBytes : 0;
                            downloadProgress = rel.SizeBytes > 0 ? 0.0 : -1.0;
                            statusText = "Downloading v" + rel.Version + " (backup source)...";
                        }
                        RaiseStatusChanged();
                    }

                    try
                    {
                        DownloadAndVerifyCandidate(candidateUrl, partPath, rel, cts);
                        downloadedAndVerified = true;
                        break;
                    }
                    catch (OperationCanceledException)
                    {
                        throw;
                    }
                    catch (Exception ex)
                    {
                        lastDownloadError = ex;
                        CleanupTempFile(partPath);
                        BridgeHelper.Log(
                            "Update download attempt " + (attempt + 1) + " of " + candidateUrls.Count +
                            " failed (" + candidateUrl + "): " + ex.Message);
                    }
                }

                if (!downloadedAndVerified)
                {
                    throw lastDownloadError ?? new InvalidOperationException("Update download failed.");
                }

                cts.Token.ThrowIfCancellationRequested();

                lock (stateLock)
                {
                    state = "installing";
                    statusText = "Installing v" + rel.Version + "...";
                }
                RaiseStatusChanged();

                if (File.Exists(newPath)) File.Delete(newPath);
                File.Move(partPath, newPath);

                if (File.Exists(oldPath)) File.Delete(oldPath);
                File.Move(exePath, oldPath);
                movedOld = true;

                try
                {
                    File.Move(newPath, exePath);
                }
                catch
                {
                    // Roll back running executable if swap fails.
                    if (movedOld && File.Exists(oldPath) && !File.Exists(exePath))
                    {
                        try { File.Move(oldPath, exePath); } catch { }
                    }
                    try { if (File.Exists(newPath)) File.Delete(newPath); } catch { }
                    throw;
                }

                lock (stateLock)
                {
                    state = "restarting";
                    statusText = "Restarting TachiMeowmi...";
                    error = "";
                }
                RaiseStatusChanged();

                restarted = true;
                if (onRestartRequested != null)
                {
                    onRestartRequested(exePath);
                }
            }
            catch (OperationCanceledException)
            {
                CleanupTempFile(partPath);
                CleanupTempFile(newPath);
                lock (stateLock)
                {
                    state = pendingRelease != null ? "available" : "idle";
                    downloadProgress = -1;
                    downloadedBytes = 0;
                    error = "";
                    statusText = pendingRelease != null
                        ? "Update canceled. v" + pendingRelease.Version + " is still available."
                        : "Update canceled.";
                }
                RaiseStatusChanged();
            }
            catch (Exception ex)
            {
                BridgeHelper.Log("Update install failed: " + ex.Message);
                CleanupTempFile(partPath);
                if (!restarted)
                {
                    CleanupTempFile(newPath);
                }
                lock (stateLock)
                {
                    state = "error";
                    downloadProgress = -1;
                    error = ex.Message;
                    statusText = ex.Message;
                }
                RaiseStatusChanged();
            }
            finally
            {
                lock (stateLock)
                {
                    if (ReferenceEquals(activeCts, cts))
                    {
                        activeCts = null;
                    }
                }
                cts.Dispose();
            }
        }

        private void DownloadAndVerifyCandidate(
            string downloadUrl,
            string partPath,
            RemoteWindowsRelease rel,
            CancellationTokenSource cts)
        {
            if (!UpdateHelper.IsHttpsUrl(downloadUrl))
            {
                throw new InvalidOperationException("Only HTTPS update downloads are allowed.");
            }

            long totalRead = 0;
            long contentLength = -1;
            string computedSha;

            using (HttpWebResponse resp = UpdateHelper.GetHttpsWithRedirects(downloadUrl, null, 60000))
            {
                int code = (int)resp.StatusCode;
                if (code < 200 || code >= 300)
                {
                    throw new InvalidOperationException("Download failed with HTTP " + code + ".");
                }
                if (!string.IsNullOrEmpty(resp.ContentType) &&
                    resp.ContentType.IndexOf("text/html", StringComparison.OrdinalIgnoreCase) >= 0)
                {
                    throw new InvalidOperationException("Download returned HTML instead of a Windows executable.");
                }

                contentLength = resp.ContentLength;
                long expectedSize = rel.SizeBytes > 0 ? rel.SizeBytes : (contentLength > 0 ? contentLength : -1);

                using (SHA256 sha = SHA256.Create())
                using (Stream input = resp.GetResponseStream())
                using (FileStream output = new FileStream(partPath, FileMode.Create, FileAccess.Write, FileShare.None))
                {
                    byte[] buffer = new byte[65536];
                    int lastPct = -1;
                    int read;
                    while ((read = input.Read(buffer, 0, buffer.Length)) > 0)
                    {
                        cts.Token.ThrowIfCancellationRequested();
                        output.Write(buffer, 0, read);
                        sha.TransformBlock(buffer, 0, read, null, 0);
                        totalRead += read;

                        double progress = expectedSize > 0
                            ? Math.Min(1.0, (double)totalRead / expectedSize)
                            : -1.0;
                        int pct = progress >= 0 ? (int)Math.Round(progress * 100.0) : -1;
                        if (pct != lastPct || expectedSize <= 0)
                        {
                            lastPct = pct;
                            lock (stateLock)
                            {
                                downloadedBytes = totalRead;
                                totalBytes = expectedSize > 0 ? expectedSize : totalRead;
                                downloadProgress = progress;
                                statusText = pct >= 0
                                    ? "Downloading v" + rel.Version + "... " + pct + "%"
                                    : "Downloading v" + rel.Version + "...";
                            }
                            RaiseStatusChanged();
                        }
                    }
                    output.Flush();
                    sha.TransformFinalBlock(new byte[0], 0, 0);
                    computedSha = BytesToLowerHex(sha.Hash);
                }
            }

            cts.Token.ThrowIfCancellationRequested();

            lock (stateLock)
            {
                state = "verifying";
                downloadProgress = 1.0;
                downloadedBytes = totalRead;
                if (totalBytes <= 0) totalBytes = totalRead;
                statusText = "Verifying update...";
            }
            RaiseStatusChanged();

            if (totalRead <= 0)
            {
                throw new InvalidOperationException("Downloaded update file is empty.");
            }
            if (contentLength > 0 && totalRead != contentLength)
            {
                throw new InvalidOperationException(
                    "Incomplete download (" + totalRead + " of " + contentLength + " bytes).");
            }
            if (rel.SizeBytes > 0 && totalRead != rel.SizeBytes)
            {
                throw new InvalidOperationException(
                    "Update size mismatch (" + totalRead + " vs " + rel.SizeBytes + " bytes).");
            }
            if (!UpdateHelper.HasPeHeader(partPath))
            {
                throw new InvalidOperationException("Downloaded file is not a valid Windows executable.");
            }
            if (!string.IsNullOrEmpty(rel.Sha256) &&
                !string.Equals(computedSha, rel.Sha256, StringComparison.Ordinal))
            {
                throw new InvalidOperationException("Update SHA-256 verification failed.");
            }
        }

        private static void CleanupTempFile(string path)
        {
            if (string.IsNullOrEmpty(path) || !File.Exists(path)) return;
            try { File.Delete(path); } catch { }
        }

        private static string BytesToLowerHex(byte[] bytes)
        {
            StringBuilder sb = new StringBuilder(bytes.Length * 2);
            for (int i = 0; i < bytes.Length; i++)
            {
                sb.Append(bytes[i].ToString("x2"));
            }
            return sb.ToString();
        }

        public void Dispose()
        {
            CancellationTokenSource cts;
            lock (stateLock)
            {
                disposed = true;
                cts = activeCts;
                activeCts = null;
            }
            if (cts != null)
            {
                try { cts.Cancel(); } catch { }
            }
        }
    }

    class DriveLibraryService
    {
        public const string DriveApiBase = "https://www.googleapis.com/drive/v3";
        public const string GoogleTokenUrl = "https://oauth2.googleapis.com/token";
        public const string LibraryFolderName = "TachiMeowmi Library";
        public const string FolderMimeType = "application/vnd.google-apps.folder";
        public const int MaxCachedCbzFiles = 15;

        private readonly object tokenLock = new object();
        private readonly object fileLocksGuard = new object();
        private readonly Dictionary<string, object> fileLocks = new Dictionary<string, object>(StringComparer.Ordinal);
        private readonly object entryCacheLock = new object();
        private readonly Dictionary<string, string[]> entryListCache = new Dictionary<string, string[]>(StringComparer.Ordinal);
        private readonly object cacheEvictLock = new object();
        private readonly object backupsFileLock = new object();
        private readonly JavaScriptSerializer serializer = new JavaScriptSerializer();

        public DriveLibraryService()
        {
            serializer.MaxJsonLength = 8 * 1024 * 1024;
        }

        public static string SanitizeDriveName(string raw, int maxLen)
        {
            if (maxLen <= 0) maxLen = 100;
            if (string.IsNullOrEmpty(raw)) return "Untitled";
            StringBuilder sb = new StringBuilder(raw.Length);
            for (int i = 0; i < raw.Length; i++)
            {
                char c = raw[i];
                if (c < 0x20) continue;
                if (c == '<' || c == '>' || c == ':' || c == '"' || c == '/' ||
                    c == '\\' || c == '|' || c == '?' || c == '*')
                {
                    sb.Append('_');
                }
                else if (char.IsWhiteSpace(c))
                {
                    sb.Append(' ');
                }
                else
                {
                    sb.Append(c);
                }
            }
            string collapsed = Regex.Replace(sb.ToString(), " +", " ").Trim(' ', '.');
            if (collapsed.Length == 0) return "Untitled";
            if (collapsed.Length > maxLen)
            {
                collapsed = collapsed.Substring(0, maxLen).Trim(' ', '.');
                if (collapsed.Length == 0) return "Untitled";
            }
            return collapsed;
        }

        public static string ComputeSha256HexPrefix(string input, int hexLen)
        {
            using (SHA256 sha = SHA256.Create())
            {
                byte[] hash = sha.ComputeHash(Encoding.UTF8.GetBytes(input ?? ""));
                StringBuilder sb = new StringBuilder(hash.Length * 2);
                for (int i = 0; i < hash.Length; i++)
                {
                    sb.Append(hash[i].ToString("x2"));
                }
                string hex = sb.ToString();
                return hex.Length > hexLen ? hex.Substring(0, hexLen) : hex;
            }
        }

        public static string ComputeChapterHash(string mangaKey, string chapterUrl)
        {
            return ComputeSha256HexPrefix((mangaKey ?? "") + "|" + (chapterUrl ?? ""), 32);
        }

        public static string ComputeMangaKeyProp(string mangaKey)
        {
            string key = mangaKey ?? "";
            if (Encoding.UTF8.GetByteCount(key) <= 90)
            {
                return key;
            }
            return ComputeSha256HexPrefix(key, 32);
        }

        public static int NaturalCompare(string a, string b)
        {
            if (ReferenceEquals(a, b)) return 0;
            if (a == null) return -1;
            if (b == null) return 1;

            int ia = 0;
            int ib = 0;
            int la = a.Length;
            int lb = b.Length;

            while (ia < la && ib < lb)
            {
                char ca = a[ia];
                char cb = b[ib];
                bool da = ca >= '0' && ca <= '9';
                bool db = cb >= '0' && cb <= '9';

                if (da && db)
                {
                    int startA = ia;
                    int startB = ib;
                    while (ia < la && a[ia] >= '0' && a[ia] <= '9') ia++;
                    while (ib < lb && b[ib] >= '0' && b[ib] <= '9') ib++;

                    int sigA = startA;
                    while (sigA < ia && a[sigA] == '0') sigA++;
                    int sigB = startB;
                    while (sigB < ib && b[sigB] == '0') sigB++;

                    int sigLenA = ia - sigA;
                    int sigLenB = ib - sigB;
                    if (sigLenA != sigLenB) return sigLenA.CompareTo(sigLenB);

                    for (int k = 0; k < sigLenA; k++)
                    {
                        int cmpDigit = a[sigA + k].CompareTo(b[sigB + k]);
                        if (cmpDigit != 0) return cmpDigit;
                    }

                    int rawLenA = ia - startA;
                    int rawLenB = ib - startB;
                    if (rawLenA != rawLenB) return rawLenA.CompareTo(rawLenB);
                }
                else
                {
                    char laChar = char.ToLowerInvariant(ca);
                    char lbChar = char.ToLowerInvariant(cb);
                    if (laChar != lbChar) return laChar.CompareTo(lbChar);
                    ia++;
                    ib++;
                }
            }

            if (ia < la) return 1;
            if (ib < lb) return -1;
            return string.CompareOrdinal(a, b);
        }

        public static bool IsValidDriveFileId(string fileId)
        {
            if (string.IsNullOrEmpty(fileId)) return false;
            if (fileId.Length < 8 || fileId.Length > 128) return false;
            for (int i = 0; i < fileId.Length; i++)
            {
                char c = fileId[i];
                bool ok = (c >= 'A' && c <= 'Z') ||
                          (c >= 'a' && c <= 'z') ||
                          (c >= '0' && c <= '9') ||
                          c == '_' || c == '-';
                if (!ok) return false;
            }
            return true;
        }

        public static bool IsImageEntryName(string entryFullName)
        {
            if (string.IsNullOrEmpty(entryFullName)) return false;
            string norm = entryFullName.Replace('\\', '/');
            if (norm.EndsWith("/")) return false;
            if (norm.StartsWith("__MACOSX/", StringComparison.OrdinalIgnoreCase) ||
                norm.IndexOf("/__MACOSX/", StringComparison.OrdinalIgnoreCase) >= 0)
            {
                return false;
            }
            string fileName = Path.GetFileName(norm);
            if (string.IsNullOrEmpty(fileName)) return false;
            if (string.Equals(fileName, "ComicInfo.xml", StringComparison.OrdinalIgnoreCase))
            {
                return false;
            }
            string ext = Path.GetExtension(fileName).ToLowerInvariant();
            switch (ext)
            {
                case ".jpg":
                case ".jpeg":
                case ".png":
                case ".webp":
                case ".gif":
                case ".avif":
                case ".bmp":
                    return true;
                default:
                    return false;
            }
        }

        public static string GetContentTypeForEntry(string entryFullName)
        {
            string ext = Path.GetExtension(entryFullName ?? "").ToLowerInvariant();
            switch (ext)
            {
                case ".jpg":
                case ".jpeg":
                    return "image/jpeg";
                case ".png":
                    return "image/png";
                case ".webp":
                    return "image/webp";
                case ".gif":
                    return "image/gif";
                case ".avif":
                    return "image/avif";
                case ".bmp":
                    return "image/bmp";
                default:
                    return "application/octet-stream";
            }
        }

        private static long GetUnixSecondsNow()
        {
            DateTime epoch = new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc);
            return (long)(DateTime.UtcNow - epoch).TotalSeconds;
        }

        private static long TryGetLong(object val, long defaultValue)
        {
            if (val == null) return defaultValue;
            try
            {
                if (val is long) return (long)val;
                if (val is int) return (int)val;
                if (val is double) return (long)(double)val;
                if (val is decimal) return (long)(decimal)val;
                long parsed;
                if (long.TryParse(Convert.ToString(val, CultureInfo.InvariantCulture), NumberStyles.Any, CultureInfo.InvariantCulture, out parsed))
                {
                    return parsed;
                }
                double dParsed;
                if (double.TryParse(Convert.ToString(val, CultureInfo.InvariantCulture), NumberStyles.Any, CultureInfo.InvariantCulture, out dParsed))
                {
                    return (long)dParsed;
                }
            }
            catch { }
            return defaultValue;
        }

        private static double TryGetDouble(object val, double defaultValue)
        {
            if (val == null) return defaultValue;
            try
            {
                if (val is double) return (double)val;
                if (val is float) return (float)val;
                if (val is int) return (int)val;
                if (val is long) return (long)val;
                if (val is decimal) return (double)(decimal)val;
                double parsed;
                if (double.TryParse(Convert.ToString(val, CultureInfo.InvariantCulture), NumberStyles.Any, CultureInfo.InvariantCulture, out parsed))
                {
                    return parsed;
                }
            }
            catch { }
            return defaultValue;
        }

        private static string GetString(Dictionary<string, object> dict, string key)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return "";
            return Convert.ToString(dict[key], CultureInfo.InvariantCulture);
        }

        private static Dictionary<string, object> GetDict(Dictionary<string, object> dict, string key)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return null;
            return dict[key] as Dictionary<string, object>;
        }

        private static string EscapeDriveQueryLiteral(string s)
        {
            return (s ?? "").Replace("\\", "\\\\").Replace("'", "\\'");
        }

        private static string ExtractGoogleError(string body, int statusCode)
        {
            if (!string.IsNullOrWhiteSpace(body))
            {
                try
                {
                    JavaScriptSerializer js = new JavaScriptSerializer();
                    Dictionary<string, object> root = js.Deserialize<Dictionary<string, object>>(body);
                    if (root != null)
                    {
                        Dictionary<string, object> errObj = GetDict(root, "error");
                        if (errObj != null)
                        {
                            string msg = GetString(errObj, "message").Trim();
                            if (msg.Length > 0) return msg + " (HTTP " + statusCode + ")";
                        }
                        string desc = GetString(root, "error_description").Trim();
                        if (desc.Length > 0) return desc + " (HTTP " + statusCode + ")";
                        string errStr = GetString(root, "error").Trim();
                        if (errStr.Length > 0) return errStr + " (HTTP " + statusCode + ")";
                    }
                }
                catch { }
            }
            return "Google Drive API request failed (HTTP " + statusCode + ").";
        }

        private string GetValidAccessToken(bool forceRefresh)
        {
            lock (tokenLock)
            {
                Dictionary<string, object> tokens = BridgeHelper.LoadTokensDict();
                if (tokens == null)
                {
                    throw new InvalidOperationException("Not signed in to Google Drive.");
                }

                long nowSec = GetUnixSecondsNow();
                string accessToken = GetString(tokens, "access_token").Trim();
                long expiresAt = TryGetLong(tokens.ContainsKey("expires_at") ? tokens["expires_at"] : null, 0);

                if (!forceRefresh && accessToken.Length > 0 && expiresAt > nowSec + 60)
                {
                    return accessToken;
                }

                string refreshToken = GetString(tokens, "refresh_token").Trim();
                if (refreshToken.Length == 0)
                {
                    throw new InvalidOperationException("Missing Google refresh token. Please sign in again.");
                }

                Dictionary<string, object> cfg = BridgeHelper.LoadConfig();
                string clientId = GetString(cfg, "googleClientId").Trim();
                string clientSecret = GetString(cfg, "googleClientSecret").Trim();
                if (clientId.Length == 0)
                {
                    throw new InvalidOperationException("Google Desktop Client ID is not configured.");
                }

                StringBuilder form = new StringBuilder();
                form.Append("client_id=").Append(Uri.EscapeDataString(clientId));
                if (clientSecret.Length > 0)
                {
                    form.Append("&client_secret=").Append(Uri.EscapeDataString(clientSecret));
                }
                form.Append("&refresh_token=").Append(Uri.EscapeDataString(refreshToken));
                form.Append("&grant_type=refresh_token");

                byte[] formBytes = Encoding.UTF8.GetBytes(form.ToString());
                HttpWebRequest req = (HttpWebRequest)WebRequest.Create(GoogleTokenUrl);
                req.Method = "POST";
                req.ContentType = "application/x-www-form-urlencoded";
                req.UserAgent = "TachiMeowmi-Windows-Launcher/2.0";
                req.Timeout = 30000;
                req.ReadWriteTimeout = 30000;
                req.ContentLength = formBytes.Length;

                using (Stream reqStream = req.GetRequestStream())
                {
                    reqStream.Write(formBytes, 0, formBytes.Length);
                }

                int respStatus = 0;
                string respBody = "";
                try
                {
                    using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
                    {
                        respStatus = (int)resp.StatusCode;
                        using (StreamReader sr = new StreamReader(resp.GetResponseStream(), Encoding.UTF8))
                        {
                            respBody = sr.ReadToEnd();
                        }
                    }
                }
                catch (WebException wex)
                {
                    HttpWebResponse errResp = wex.Response as HttpWebResponse;
                    if (errResp != null)
                    {
                        using (errResp)
                        {
                            respStatus = (int)errResp.StatusCode;
                            using (StreamReader sr = new StreamReader(errResp.GetResponseStream(), Encoding.UTF8))
                            {
                                respBody = sr.ReadToEnd();
                            }
                        }
                    }
                    else
                    {
                        throw new InvalidOperationException("Could not refresh Google token: " + wex.Message);
                    }
                }

                if (respStatus < 200 || respStatus >= 300)
                {
                    throw new InvalidOperationException("Google token refresh failed: " + ExtractGoogleError(respBody, respStatus));
                }

                Dictionary<string, object> data = serializer.Deserialize<Dictionary<string, object>>(respBody);
                string newAccess = GetString(data, "access_token").Trim();
                if (newAccess.Length == 0)
                {
                    throw new InvalidOperationException("Google token refresh returned no access_token.");
                }

                long expiresIn = TryGetLong(data != null && data.ContainsKey("expires_in") ? data["expires_in"] : null, 3600);
                tokens["access_token"] = newAccess;
                tokens["expires_at"] = GetUnixSecondsNow() + expiresIn;
                string newRefresh = GetString(data, "refresh_token").Trim();
                if (newRefresh.Length > 0)
                {
                    tokens["refresh_token"] = newRefresh;
                }
                string newScope = GetString(data, "scope").Trim();
                if (newScope.Length > 0)
                {
                    tokens["scope"] = newScope;
                }
                string newType = GetString(data, "token_type").Trim();
                if (newType.Length > 0)
                {
                    tokens["token_type"] = newType;
                }

                BridgeHelper.AtomicWriteText(BridgeHelper.GetTokensPath(), serializer.Serialize(tokens));
                return newAccess;
            }
        }

        private string DriveRequestText(string method, string url, bool allowRetry401, out int statusCode)
        {
            string token = GetValidAccessToken(false);
            string body = ExecuteDriveTextRequest(method, url, token, out statusCode);
            if (statusCode == 401 && allowRetry401)
            {
                token = GetValidAccessToken(true);
                body = ExecuteDriveTextRequest(method, url, token, out statusCode);
            }
            return body;
        }

        private static string ExecuteDriveTextRequest(string method, string url, string bearerToken, out int statusCode)
        {
            HttpWebRequest req = (HttpWebRequest)WebRequest.Create(url);
            req.Method = method;
            req.UserAgent = "TachiMeowmi-Windows-Launcher/2.0";
            req.Headers["Authorization"] = "Bearer " + bearerToken;
            req.Timeout = 30000;
            req.ReadWriteTimeout = 30000;

            try
            {
                using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
                {
                    statusCode = (int)resp.StatusCode;
                    Stream s = resp.GetResponseStream();
                    if (s == null) return "";
                    using (StreamReader sr = new StreamReader(s, Encoding.UTF8))
                    {
                        return sr.ReadToEnd();
                    }
                }
            }
            catch (WebException wex)
            {
                HttpWebResponse errResp = wex.Response as HttpWebResponse;
                if (errResp != null)
                {
                    using (errResp)
                    {
                        statusCode = (int)errResp.StatusCode;
                        Stream s = errResp.GetResponseStream();
                        if (s == null) return "";
                        using (StreamReader sr = new StreamReader(s, Encoding.UTF8))
                        {
                            return sr.ReadToEnd();
                        }
                    }
                }
                throw new InvalidOperationException("Network error contacting Google Drive: " + wex.Message);
            }
        }

        private List<Dictionary<string, object>> DriveListFiles(string q, string fields, int pageSize)
        {
            List<Dictionary<string, object>> results = new List<Dictionary<string, object>>();
            string pageToken = null;
            int safetyPages = 0;

            do
            {
                StringBuilder url = new StringBuilder();
                url.Append(DriveApiBase).Append("/files?spaces=drive");
                url.Append("&pageSize=").Append(pageSize.ToString(CultureInfo.InvariantCulture));
                url.Append("&fields=").Append(Uri.EscapeDataString("nextPageToken," + fields));
                url.Append("&q=").Append(Uri.EscapeDataString(q));
                if (!string.IsNullOrEmpty(pageToken))
                {
                    url.Append("&pageToken=").Append(Uri.EscapeDataString(pageToken));
                }

                int status;
                string body = DriveRequestText("GET", url.ToString(), true, out status);
                if (status < 200 || status >= 300)
                {
                    throw new InvalidOperationException(ExtractGoogleError(body, status));
                }

                Dictionary<string, object> data = serializer.Deserialize<Dictionary<string, object>>(body);
                if (data != null && data.ContainsKey("files") && data["files"] is System.Collections.ArrayList)
                {
                    System.Collections.ArrayList arr = (System.Collections.ArrayList)data["files"];
                    for (int i = 0; i < arr.Count; i++)
                    {
                        Dictionary<string, object> item = arr[i] as Dictionary<string, object>;
                        if (item != null) results.Add(item);
                    }
                }
                else if (data != null && data.ContainsKey("files") && data["files"] is object[])
                {
                    object[] arr = (object[])data["files"];
                    for (int i = 0; i < arr.Length; i++)
                    {
                        Dictionary<string, object> item = arr[i] as Dictionary<string, object>;
                        if (item != null) results.Add(item);
                    }
                }

                pageToken = data != null ? GetString(data, "nextPageToken").Trim() : "";
                safetyPages++;
            } while (!string.IsNullOrEmpty(pageToken) && safetyPages < 20);

            return results;
        }

        private Dictionary<string, object> DriveGetFileMetadata(string fileId)
        {
            string url = DriveApiBase + "/files/" + Uri.EscapeDataString(fileId) +
                "?fields=" + Uri.EscapeDataString("id,name,mimeType,size,modifiedTime,parents,trashed,appProperties");
            int status;
            string body = DriveRequestText("GET", url, true, out status);
            if (status == 404) return null;
            if (status < 200 || status >= 300)
            {
                throw new InvalidOperationException(ExtractGoogleError(body, status));
            }
            Dictionary<string, object> data = serializer.Deserialize<Dictionary<string, object>>(body);
            if (data == null) return null;
            if (data.ContainsKey("trashed") && data["trashed"] is bool && (bool)data["trashed"])
            {
                return null;
            }
            return data;
        }

        private string FindRootFolderId()
        {
            string fields = "files(id,name,modifiedTime,appProperties)";
            string qRole = "mimeType = '" + FolderMimeType + "' and trashed = false and " +
                "appProperties has { key='tachimeowmiRole' and value='library_root' }";
            List<Dictionary<string, object>> found = DriveListFiles(qRole, fields, 10);
            if (found.Count > 0)
            {
                return GetString(found[0], "id");
            }

            string qName = "mimeType = '" + FolderMimeType + "' and trashed = false and " +
                "name = '" + EscapeDriveQueryLiteral(LibraryFolderName) + "'";
            found = DriveListFiles(qName, fields, 10);
            if (found.Count > 0)
            {
                return GetString(found[0], "id");
            }
            return "";
        }

        private string FindMangaFolderId(string rootFolderId, string mangaKey, string title)
        {
            if (string.IsNullOrEmpty(rootFolderId)) return "";
            string fields = "files(id,name,modifiedTime,appProperties)";
            string escRoot = EscapeDriveQueryLiteral(rootFolderId);

            if (!string.IsNullOrWhiteSpace(mangaKey))
            {
                string keyProp = ComputeMangaKeyProp(mangaKey.Trim());
                string qKey = "'" + escRoot + "' in parents and mimeType = '" + FolderMimeType + "' and trashed = false and " +
                    "appProperties has { key='tachimeowmiMangaKey' and value='" + EscapeDriveQueryLiteral(keyProp) + "' }";
                List<Dictionary<string, object>> byKey = DriveListFiles(qKey, fields, 10);
                if (byKey.Count > 0)
                {
                    return GetString(byKey[0], "id");
                }
            }

            if (!string.IsNullOrWhiteSpace(title))
            {
                string sanitized = SanitizeDriveName(title, 100);
                string qTitle = "'" + escRoot + "' in parents and mimeType = '" + FolderMimeType + "' and trashed = false and " +
                    "name = '" + EscapeDriveQueryLiteral(sanitized) + "'";
                List<Dictionary<string, object>> byTitle = DriveListFiles(qTitle, fields, 10);
                if (byTitle.Count > 0)
                {
                    return GetString(byTitle[0], "id");
                }
            }

            return "";
        }

        private static bool IsCbzFile(Dictionary<string, object> file)
        {
            if (file == null) return false;
            string mime = GetString(file, "mimeType");
            if (string.Equals(mime, FolderMimeType, StringComparison.OrdinalIgnoreCase)) return false;
            string name = GetString(file, "name");
            return name.EndsWith(".cbz", StringComparison.OrdinalIgnoreCase) ||
                   string.Equals(mime, "application/vnd.comicbook+zip", StringComparison.OrdinalIgnoreCase);
        }

        private static Dictionary<string, object> MapFolder(Dictionary<string, object> file)
        {
            Dictionary<string, object> appProps = GetDict(file, "appProperties");
            Dictionary<string, object> dto = new Dictionary<string, object>();
            dto["id"] = GetString(file, "id");
            dto["name"] = GetString(file, "name");
            dto["mangaKey"] = GetString(appProps, "tachimeowmiMangaKey");
            dto["modifiedTime"] = GetString(file, "modifiedTime");
            return dto;
        }

        private static Dictionary<string, object> MapChapter(Dictionary<string, object> file)
        {
            Dictionary<string, object> appProps = GetDict(file, "appProperties");
            Dictionary<string, object> dto = new Dictionary<string, object>();
            dto["id"] = GetString(file, "id");
            dto["name"] = GetString(file, "name");
            dto["size"] = TryGetLong(file.ContainsKey("size") ? file["size"] : null, 0);
            dto["modifiedTime"] = GetString(file, "modifiedTime");
            dto["mangaKey"] = GetString(appProps, "tachimeowmiMangaKey");
            dto["chapterHash"] = GetString(appProps, "tachimeowmiChapterHash");
            dto["chapterNumber"] = TryGetDouble(
                appProps != null && appProps.ContainsKey("tachimeowmiChapterNum") ? appProps["tachimeowmiChapterNum"] : null,
                -1);
            return dto;
        }

        private static string GetFirstParent(Dictionary<string, object> file)
        {
            if (file == null || !file.ContainsKey("parents") || file["parents"] == null) return "";
            if (file["parents"] is System.Collections.ArrayList)
            {
                System.Collections.ArrayList arr = (System.Collections.ArrayList)file["parents"];
                if (arr.Count > 0 && arr[0] != null) return Convert.ToString(arr[0], CultureInfo.InvariantCulture);
            }
            else if (file["parents"] is object[])
            {
                object[] arr = (object[])file["parents"];
                if (arr.Length > 0 && arr[0] != null) return Convert.ToString(arr[0], CultureInfo.InvariantCulture);
            }
            return "";
        }

        public Dictionary<string, object> ListLibrary(string folderId)
        {
            Dictionary<string, object> result = new Dictionary<string, object>();
            List<Dictionary<string, object>> folders = new List<Dictionary<string, object>>();
            List<Dictionary<string, object>> chapters = new List<Dictionary<string, object>>();

            if (!BridgeHelper.HasDriveFileScope())
            {
                result["ok"] = true;
                result["hasDriveFileScope"] = false;
                result["rootFolderId"] = "";
                result["folders"] = folders;
                result["chapters"] = chapters;
                return result;
            }

            string rootId = FindRootFolderId();
            if (string.IsNullOrEmpty(rootId))
            {
                result["ok"] = true;
                result["hasDriveFileScope"] = true;
                result["rootFolderId"] = "";
                result["folders"] = folders;
                result["chapters"] = chapters;
                return result;
            }

            string targetId = string.IsNullOrWhiteSpace(folderId) ? rootId : folderId.Trim();
            if (!IsValidDriveFileId(targetId))
            {
                throw new ArgumentException("Invalid Drive folderId.");
            }

            string fields = "files(id,name,mimeType,size,modifiedTime,appProperties)";
            string q = "'" + EscapeDriveQueryLiteral(targetId) + "' in parents and trashed = false";
            List<Dictionary<string, object>> items = DriveListFiles(q, fields, 1000);

            for (int i = 0; i < items.Count; i++)
            {
                Dictionary<string, object> item = items[i];
                string mime = GetString(item, "mimeType");
                if (string.Equals(mime, FolderMimeType, StringComparison.OrdinalIgnoreCase))
                {
                    if (string.IsNullOrWhiteSpace(folderId))
                    {
                        folders.Add(MapFolder(item));
                    }
                }
                else if (IsCbzFile(item))
                {
                    chapters.Add(MapChapter(item));
                }
            }

            folders.Sort(delegate(Dictionary<string, object> x, Dictionary<string, object> y)
            {
                return NaturalCompare(GetString(x, "name"), GetString(y, "name"));
            });
            chapters.Sort(delegate(Dictionary<string, object> x, Dictionary<string, object> y)
            {
                return NaturalCompare(GetString(x, "name"), GetString(y, "name"));
            });

            result["ok"] = true;
            result["hasDriveFileScope"] = true;
            result["rootFolderId"] = rootId;
            result["folders"] = folders;
            result["chapters"] = chapters;
            return result;
        }

        public Dictionary<string, object> GetMangaChapters(string mangaKey, string title)
        {
            Dictionary<string, object> result = new Dictionary<string, object>();
            List<Dictionary<string, object>> chapters = new List<Dictionary<string, object>>();

            if (!BridgeHelper.HasDriveFileScope())
            {
                result["ok"] = true;
                result["hasDriveFileScope"] = false;
                result["folderId"] = "";
                result["chapters"] = chapters;
                return result;
            }

            string rootId = FindRootFolderId();
            string folderId = FindMangaFolderId(rootId, mangaKey, title);
            if (string.IsNullOrEmpty(folderId))
            {
                result["ok"] = true;
                result["hasDriveFileScope"] = true;
                result["folderId"] = "";
                result["chapters"] = chapters;
                return result;
            }

            string fields = "files(id,name,mimeType,size,modifiedTime,appProperties)";
            string q = "'" + EscapeDriveQueryLiteral(folderId) + "' in parents and trashed = false";
            List<Dictionary<string, object>> items = DriveListFiles(q, fields, 1000);
            for (int i = 0; i < items.Count; i++)
            {
                if (IsCbzFile(items[i]))
                {
                    chapters.Add(MapChapter(items[i]));
                }
            }

            chapters.Sort(delegate(Dictionary<string, object> x, Dictionary<string, object> y)
            {
                return NaturalCompare(GetString(x, "name"), GetString(y, "name"));
            });

            result["ok"] = true;
            result["hasDriveFileScope"] = true;
            result["folderId"] = folderId;
            result["chapters"] = chapters;
            return result;
        }

        private object GetFileLock(string fileId)
        {
            lock (fileLocksGuard)
            {
                object lockObj;
                if (!fileLocks.TryGetValue(fileId, out lockObj))
                {
                    lockObj = new object();
                    fileLocks[fileId] = lockObj;
                }
                return lockObj;
            }
        }

        private static string GetCachedCbzPath(string fileId)
        {
            return Path.Combine(BridgeHelper.GetDriveCacheDir(), fileId + ".cbz");
        }

        private string EnsureCbzCached(string fileId)
        {
            if (!IsValidDriveFileId(fileId))
            {
                throw new ArgumentException("Invalid Drive fileId.");
            }

            string cacheDir = BridgeHelper.GetDriveCacheDir();
            Directory.CreateDirectory(cacheDir);
            string destPath = GetCachedCbzPath(fileId);

            lock (GetFileLock(fileId))
            {
                if (File.Exists(destPath))
                {
                    try
                    {
                        FileInfo fi = new FileInfo(destPath);
                        if (fi.Length > 0)
                        {
                            File.SetLastWriteTimeUtc(destPath, DateTime.UtcNow);
                            return destPath;
                        }
                    }
                    catch { }
                }

                string partPath = Path.Combine(cacheDir, fileId + "." + Guid.NewGuid().ToString("N") + ".part");
                try
                {
                    DownloadDriveMedia(fileId, partPath, true);
                    FileInfo pfi = new FileInfo(partPath);
                    if (!pfi.Exists || pfi.Length == 0)
                    {
                        throw new InvalidOperationException("Downloaded chapter archive is empty.");
                    }

                    if (File.Exists(destPath))
                    {
                        try
                        {
                            File.Replace(partPath, destPath, null);
                        }
                        catch
                        {
                            File.Delete(destPath);
                            File.Move(partPath, destPath);
                        }
                    }
                    else
                    {
                        File.Move(partPath, destPath);
                    }

                    try { File.SetLastWriteTimeUtc(destPath, DateTime.UtcNow); } catch { }
                    lock (entryCacheLock)
                    {
                        entryListCache.Remove(fileId);
                    }
                }
                finally
                {
                    if (File.Exists(partPath))
                    {
                        try { File.Delete(partPath); } catch { }
                    }
                }
            }

            EvictCacheIfNeeded();
            return destPath;
        }

        private void DownloadDriveMedia(string fileId, string partPath, bool allowRetry401)
        {
            string url = DriveApiBase + "/files/" + Uri.EscapeDataString(fileId) + "?alt=media";
            string token = GetValidAccessToken(false);
            int status = ExecuteDriveMediaDownload(url, token, partPath);
            if (status == 401 && allowRetry401)
            {
                token = GetValidAccessToken(true);
                status = ExecuteDriveMediaDownload(url, token, partPath);
            }
            if (status < 200 || status >= 300)
            {
                throw new InvalidOperationException("Failed to download chapter from Google Drive (HTTP " + status + ").");
            }
        }

        private static int ExecuteDriveMediaDownload(string url, string bearerToken, string destPath)
        {
            HttpWebRequest req = (HttpWebRequest)WebRequest.Create(url);
            req.Method = "GET";
            req.UserAgent = "TachiMeowmi-Windows-Launcher/2.0";
            req.Headers["Authorization"] = "Bearer " + bearerToken;
            req.Timeout = 60000;
            req.ReadWriteTimeout = 60000;

            try
            {
                using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
                {
                    int code = (int)resp.StatusCode;
                    using (Stream input = resp.GetResponseStream())
                    using (FileStream output = new FileStream(destPath, FileMode.Create, FileAccess.Write, FileShare.None))
                    {
                        byte[] buffer = new byte[65536];
                        int read;
                        while ((read = input.Read(buffer, 0, buffer.Length)) > 0)
                        {
                            output.Write(buffer, 0, read);
                        }
                    }
                    return code;
                }
            }
            catch (WebException wex)
            {
                HttpWebResponse errResp = wex.Response as HttpWebResponse;
                if (errResp != null)
                {
                    using (errResp)
                    {
                        return (int)errResp.StatusCode;
                    }
                }
                throw new InvalidOperationException("Network error downloading chapter from Google Drive: " + wex.Message);
            }
        }

        private void EvictCacheIfNeeded()
        {
            lock (cacheEvictLock)
            {
                try
                {
                    string cacheDir = BridgeHelper.GetDriveCacheDir();
                    if (!Directory.Exists(cacheDir)) return;
                    DirectoryInfo di = new DirectoryInfo(cacheDir);
                    FileInfo[] files = di.GetFiles("*.cbz");
                    if (files.Length <= MaxCachedCbzFiles) return;

                    Array.Sort(files, delegate(FileInfo x, FileInfo y)
                    {
                        return y.LastWriteTimeUtc.CompareTo(x.LastWriteTimeUtc);
                    });

                    for (int i = MaxCachedCbzFiles; i < files.Length; i++)
                    {
                        try
                        {
                            string id = Path.GetFileNameWithoutExtension(files[i].Name);
                            files[i].Delete();
                            lock (entryCacheLock)
                            {
                                entryListCache.Remove(id);
                            }
                        }
                        catch { }
                    }
                }
                catch { }
            }
        }

        private string[] GetSortedImageEntries(string fileId, string cbzPath)
        {
            lock (entryCacheLock)
            {
                string[] cached;
                if (entryListCache.TryGetValue(fileId, out cached))
                {
                    return cached;
                }
            }

            List<string> entries = new List<string>();
            using (ZipArchive archive = ZipFile.OpenRead(cbzPath))
            {
                foreach (ZipArchiveEntry entry in archive.Entries)
                {
                    if (IsImageEntryName(entry.FullName))
                    {
                        entries.Add(entry.FullName);
                    }
                }
            }

            entries.Sort(NaturalCompare);
            string[] arr = entries.ToArray();
            lock (entryCacheLock)
            {
                entryListCache[fileId] = arr;
            }
            return arr;
        }

        public Dictionary<string, object> ResolveChapterPages(
            string fileId,
            string mangaKey,
            string chapterUrl,
            string title,
            string chapterName,
            string chapterNumStr,
            string sessionToken)
        {
            Dictionary<string, object> notFound = new Dictionary<string, object>();
            notFound["ok"] = true;
            notFound["found"] = false;
            notFound["pages"] = new string[0];

            if (!BridgeHelper.HasDriveFileScope())
            {
                return notFound;
            }

            Dictionary<string, object> meta = null;
            if (!string.IsNullOrWhiteSpace(fileId))
            {
                string trimmedId = fileId.Trim();
                if (!IsValidDriveFileId(trimmedId))
                {
                    throw new ArgumentException("Invalid Drive fileId.");
                }
                meta = DriveGetFileMetadata(trimmedId);
            }
            else
            {
                string chapterHash = "";
                if (!string.IsNullOrWhiteSpace(mangaKey) && !string.IsNullOrWhiteSpace(chapterUrl))
                {
                    chapterHash = ComputeChapterHash(mangaKey.Trim(), chapterUrl.Trim());
                    string fields = "files(id,name,mimeType,size,modifiedTime,parents,appProperties)";
                    string qHash = "trashed = false and appProperties has { key='tachimeowmiChapterHash' and value='" +
                        EscapeDriveQueryLiteral(chapterHash) + "' }";
                    List<Dictionary<string, object>> byHash = DriveListFiles(qHash, fields, 10);
                    for (int i = 0; i < byHash.Count; i++)
                    {
                        if (IsCbzFile(byHash[i]))
                        {
                            meta = byHash[i];
                            break;
                        }
                    }
                }

                if (meta == null && (!string.IsNullOrWhiteSpace(title) || !string.IsNullOrWhiteSpace(mangaKey)))
                {
                    string rootId = FindRootFolderId();
                    string folderId = FindMangaFolderId(rootId, mangaKey, title);
                    if (!string.IsNullOrEmpty(folderId))
                    {
                        string fields = "files(id,name,mimeType,size,modifiedTime,parents,appProperties)";
                        string q = "'" + EscapeDriveQueryLiteral(folderId) + "' in parents and trashed = false";
                        List<Dictionary<string, object>> items = DriveListFiles(q, fields, 1000);

                        double targetNum = TryGetDouble(chapterNumStr, -1);
                        string sanitizedName = !string.IsNullOrWhiteSpace(chapterName)
                            ? SanitizeDriveName(chapterName, 115)
                            : "";

                        // 1. Match by chapterHash
                        if (!string.IsNullOrEmpty(chapterHash))
                        {
                            for (int i = 0; i < items.Count; i++)
                            {
                                if (!IsCbzFile(items[i])) continue;
                                Dictionary<string, object> ap = GetDict(items[i], "appProperties");
                                if (string.Equals(GetString(ap, "tachimeowmiChapterHash"), chapterHash, StringComparison.OrdinalIgnoreCase))
                                {
                                    meta = items[i];
                                    break;
                                }
                            }
                        }

                        // 2. Fallback match by chapter number
                        if (meta == null && targetNum >= 0)
                        {
                            for (int i = 0; i < items.Count; i++)
                            {
                                if (!IsCbzFile(items[i])) continue;
                                Dictionary<string, object> ap = GetDict(items[i], "appProperties");
                                double itemNum = TryGetDouble(
                                    ap != null && ap.ContainsKey("tachimeowmiChapterNum") ? ap["tachimeowmiChapterNum"] : null,
                                    -1);
                                if (itemNum >= 0 && Math.Abs(itemNum - targetNum) < 0.0001)
                                {
                                    meta = items[i];
                                    break;
                                }
                            }
                        }

                        // 3. Fallback match by sanitized chapter filename stem
                        if (meta == null && !string.IsNullOrEmpty(sanitizedName))
                        {
                            for (int i = 0; i < items.Count; i++)
                            {
                                if (!IsCbzFile(items[i])) continue;
                                string stem = Path.GetFileNameWithoutExtension(GetString(items[i], "name"));
                                if (string.Equals(stem, sanitizedName, StringComparison.OrdinalIgnoreCase) ||
                                    stem.EndsWith(" - " + sanitizedName, StringComparison.OrdinalIgnoreCase))
                                {
                                    meta = items[i];
                                    break;
                                }
                            }
                        }
                    }
                }
            }

            if (meta == null)
            {
                return notFound;
            }

            string resolvedId = GetString(meta, "id");
            if (!IsValidDriveFileId(resolvedId))
            {
                return notFound;
            }

            string cbzPath = EnsureCbzCached(resolvedId);
            string[] entries;
            try
            {
                entries = GetSortedImageEntries(resolvedId, cbzPath);
            }
            catch (InvalidDataException)
            {
                EvictCachedFile(resolvedId);
                cbzPath = EnsureCbzCached(resolvedId);
                entries = GetSortedImageEntries(resolvedId, cbzPath);
            }

            string escapedToken = Uri.EscapeDataString(sessionToken ?? "");
            string[] pageUrls = new string[entries.Length];
            for (int i = 0; i < entries.Length; i++)
            {
                pageUrls[i] = Program.SyncApiBase + "/drive/chapter/page/" + resolvedId + "/" +
                    i.ToString(CultureInfo.InvariantCulture) + "?token=" + escapedToken;
            }

            Dictionary<string, object> result = new Dictionary<string, object>();
            result["ok"] = true;
            result["found"] = true;
            result["fileId"] = resolvedId;
            result["name"] = GetString(meta, "name");
            result["parentFolderId"] = GetFirstParent(meta);
            result["pageCount"] = pageUrls.Length;
            result["pages"] = pageUrls;
            return result;
        }

        public bool ReadPageBytes(
            string fileId,
            int pageIndex,
            out byte[] data,
            out string contentType,
            out int httpStatus,
            out string errorCode,
            out string errorMessage)
        {
            data = null;
            contentType = "application/octet-stream";
            httpStatus = 500;
            errorCode = "INTERNAL_ERROR";
            errorMessage = "Could not read chapter page.";

            if (!IsValidDriveFileId(fileId))
            {
                httpStatus = 400;
                errorCode = "INVALID_FILE_ID";
                errorMessage = "Invalid Drive fileId.";
                return false;
            }
            if (pageIndex < 0)
            {
                httpStatus = 400;
                errorCode = "INVALID_PAGE_INDEX";
                errorMessage = "Invalid page index.";
                return false;
            }

            string cbzPath = EnsureCbzCached(fileId);
            string[] entries;
            try
            {
                entries = GetSortedImageEntries(fileId, cbzPath);
            }
            catch (InvalidDataException)
            {
                EvictCachedFile(fileId);
                cbzPath = EnsureCbzCached(fileId);
                entries = GetSortedImageEntries(fileId, cbzPath);
            }

            if (pageIndex >= entries.Length)
            {
                httpStatus = 404;
                errorCode = "PAGE_NOT_FOUND";
                errorMessage = "Page index out of range.";
                return false;
            }

            string targetName = entries[pageIndex];
            try
            {
                File.SetLastWriteTimeUtc(cbzPath, DateTime.UtcNow);
            }
            catch { }

            using (ZipArchive archive = ZipFile.OpenRead(cbzPath))
            {
                ZipArchiveEntry entry = archive.GetEntry(targetName);
                if (entry == null)
                {
                    lock (entryCacheLock)
                    {
                        entryListCache.Remove(fileId);
                    }
                    httpStatus = 404;
                    errorCode = "PAGE_NOT_FOUND";
                    errorMessage = "Page entry not found in archive.";
                    return false;
                }

                using (Stream s = entry.Open())
                using (MemoryStream ms = new MemoryStream())
                {
                    byte[] buffer = new byte[65536];
                    int read;
                    while ((read = s.Read(buffer, 0, buffer.Length)) > 0)
                    {
                        ms.Write(buffer, 0, read);
                    }
                    data = ms.ToArray();
                }
            }

            contentType = GetContentTypeForEntry(targetName);
            httpStatus = 200;
            errorCode = null;
            errorMessage = null;
            return true;
        }

        private void EvictCachedFile(string fileId)
        {
            if (!IsValidDriveFileId(fileId)) return;
            lock (entryCacheLock)
            {
                entryListCache.Remove(fileId);
            }
            string path = GetCachedCbzPath(fileId);
            if (File.Exists(path))
            {
                try { File.Delete(path); } catch { }
            }
        }

        public bool DeleteChapter(string fileId, string chapterHash)
        {
            string targetId = (fileId ?? "").Trim();
            string targetHash = (chapterHash ?? "").Trim();

            if (!BridgeHelper.HasDriveFileScope())
            {
                throw new InvalidOperationException("Google Drive file access scope is not granted.");
            }

            if (targetId.Length == 0 && targetHash.Length > 0)
            {
                string fields = "files(id,name,mimeType)";
                string q = "trashed = false and appProperties has { key='tachimeowmiChapterHash' and value='" +
                    EscapeDriveQueryLiteral(targetHash) + "' }";
                List<Dictionary<string, object>> found = DriveListFiles(q, fields, 10);
                if (found.Count > 0)
                {
                    targetId = GetString(found[0], "id");
                }
                else
                {
                    targetId = LookupFileIdInBackupsIndex(targetHash);
                }
            }

            if (targetId.Length == 0)
            {
                return false;
            }
            if (!IsValidDriveFileId(targetId))
            {
                throw new ArgumentException("Invalid Drive fileId.");
            }

            string url = DriveApiBase + "/files/" + Uri.EscapeDataString(targetId);
            int status;
            string body = DriveRequestText("DELETE", url, true, out status);
            if (status != 200 && status != 204 && status != 404)
            {
                throw new InvalidOperationException(ExtractGoogleError(body, status));
            }

            EvictCachedFile(targetId);
            RemoveFromBackupsIndex(targetId, targetHash);
            return status != 404;
        }

        private string LookupFileIdInBackupsIndex(string chapterHash)
        {
            lock (backupsFileLock)
            {
                string path = BridgeHelper.GetDriveBackupsIndexPath();
                if (!File.Exists(path)) return "";
                try
                {
                    string raw = File.ReadAllText(path, Encoding.UTF8);
                    Dictionary<string, object> root = serializer.Deserialize<Dictionary<string, object>>(raw);
                    if (root == null) return "";
                    foreach (KeyValuePair<string, object> kv in root)
                    {
                        Dictionary<string, object> entry = kv.Value as Dictionary<string, object>;
                        if (entry == null) continue;
                        string hash = GetString(entry, "chapterHash");
                        if (string.Equals(kv.Key, chapterHash, StringComparison.OrdinalIgnoreCase) ||
                            string.Equals(hash, chapterHash, StringComparison.OrdinalIgnoreCase))
                        {
                            return GetString(entry, "driveFileId");
                        }
                    }
                }
                catch { }
                return "";
            }
        }

        private void RemoveFromBackupsIndex(string fileId, string chapterHash)
        {
            lock (backupsFileLock)
            {
                string path = BridgeHelper.GetDriveBackupsIndexPath();
                if (!File.Exists(path)) return;
                try
                {
                    string raw = File.ReadAllText(path, Encoding.UTF8);
                    Dictionary<string, object> root = serializer.Deserialize<Dictionary<string, object>>(raw);
                    if (root == null) return;

                    bool modified = false;
                    Dictionary<string, object> targetMap = root;
                    Dictionary<string, object> nested = GetDict(root, "entries");
                    if (nested != null)
                    {
                        targetMap = nested;
                    }

                    List<string> toRemove = new List<string>();
                    foreach (KeyValuePair<string, object> kv in targetMap)
                    {
                        Dictionary<string, object> entry = kv.Value as Dictionary<string, object>;
                        if (entry == null) continue;
                        string entryFileId = GetString(entry, "driveFileId");
                        string entryHash = GetString(entry, "chapterHash");
                        bool matchId = !string.IsNullOrEmpty(fileId) &&
                            string.Equals(entryFileId, fileId, StringComparison.Ordinal);
                        bool matchHash = !string.IsNullOrEmpty(chapterHash) &&
                            (string.Equals(kv.Key, chapterHash, StringComparison.OrdinalIgnoreCase) ||
                             string.Equals(entryHash, chapterHash, StringComparison.OrdinalIgnoreCase));
                        if (matchId || matchHash)
                        {
                            toRemove.Add(kv.Key);
                        }
                    }

                    for (int i = 0; i < toRemove.Count; i++)
                    {
                        targetMap.Remove(toRemove[i]);
                        modified = true;
                    }

                    if (modified)
                    {
                        BridgeHelper.AtomicWriteText(path, serializer.Serialize(root));
                    }
                }
                catch { }
            }
        }
    }

    class SyncHttpServer : IDisposable
    {
        private static readonly string[] AllowedOrigins = new string[]
        {
            "http://127.0.0.1:4567",
            "http://localhost:4567"
        };
        private const int MaxBodyBytes = 65536;

        private readonly string prefix;
        private readonly string sessionToken;
        private readonly SyncService syncService;
        private readonly AppUpdateService updateService;
        private readonly DriveLibraryService driveService;
        private readonly JavaScriptSerializer serializer = new JavaScriptSerializer();
        private HttpListener listener;
        private Thread acceptThread;
        private volatile bool running;

        public SyncHttpServer(
            string prefix,
            string sessionToken,
            SyncService syncService,
            AppUpdateService updateService,
            DriveLibraryService driveService)
        {
            this.prefix = prefix;
            this.sessionToken = sessionToken;
            this.syncService = syncService;
            this.updateService = updateService;
            this.driveService = driveService;
        }

        public static bool IsAllowedOrigin(string origin)
        {
            if (string.IsNullOrEmpty(origin)) return false;
            for (int i = 0; i < AllowedOrigins.Length; i++)
            {
                if (string.Equals(origin, AllowedOrigins[i], StringComparison.Ordinal))
                {
                    return true;
                }
            }
            return false;
        }

        public static bool IsHandshakeOriginAllowed(string origin)
        {
            return !string.IsNullOrEmpty(origin) && IsAllowedOrigin(origin);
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
                    WriteError(ctx.Response, 500, "INTERNAL_ERROR", ex.Message);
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
            bool originAllowed = originPresent && IsAllowedOrigin(origin);

            if (originAllowed)
            {
                resp.Headers["Access-Control-Allow-Origin"] = origin;
                resp.Headers["Access-Control-Allow-Headers"] = "Content-Type, X-Meowmi-Token";
                resp.Headers["Access-Control-Allow-Methods"] = "GET, POST, OPTIONS";
                resp.Headers["Vary"] = "Origin";
            }

            resp.Headers["Cache-Control"] = "no-store, no-cache, must-revalidate";
            resp.Headers["Pragma"] = "no-cache";
            resp.Headers["X-Content-Type-Options"] = "nosniff";

            string method = (req.HttpMethod ?? "").ToUpperInvariant();
            if (method == "OPTIONS")
            {
                if (!originAllowed)
                {
                    WriteError(resp, 403, "ORIGIN_NOT_ALLOWED", "Origin not allowed.");
                    return;
                }
                resp.StatusCode = 204;
                resp.Close();
                return;
            }

            if (originPresent && !originAllowed)
            {
                WriteError(resp, 403, "ORIGIN_NOT_ALLOWED", "Origin not allowed.");
                return;
            }

            string rawPath = (req.Url != null ? req.Url.AbsolutePath : "").TrimEnd('/');
            string path = rawPath.ToLowerInvariant();
            Dictionary<string, string> query = ParseQueryString(req.Url != null ? req.Url.Query : "");

            if (method == "GET" && path.StartsWith("/drive/chapter/page/", StringComparison.Ordinal))
            {
                string queryToken;
                if (!query.TryGetValue("token", out queryToken) || !BridgeHelper.FixedTimeEquals(queryToken, sessionToken))
                {
                    WriteError(resp, 403, "INVALID_TOKEN", "Invalid or missing token.");
                    return;
                }
                if (driveService == null)
                {
                    WriteError(resp, 503, "DRIVE_UNAVAILABLE", "Drive library service is not available.");
                    return;
                }

                string tail = rawPath.Substring("/drive/chapter/page/".Length);
                int slashIdx = tail.IndexOf('/');
                if (slashIdx <= 0 || slashIdx >= tail.Length - 1)
                {
                    WriteError(resp, 400, "INVALID_REQUEST", "Expected /drive/chapter/page/<fileId>/<pageIndex>.");
                    return;
                }

                string fileId = tail.Substring(0, slashIdx);
                string pageIdxStr = tail.Substring(slashIdx + 1);
                int pageIndex;
                if (!DriveLibraryService.IsValidDriveFileId(fileId) ||
                    !int.TryParse(pageIdxStr, NumberStyles.None, CultureInfo.InvariantCulture, out pageIndex) ||
                    pageIndex < 0)
                {
                    WriteError(resp, 400, "INVALID_REQUEST", "Invalid fileId or pageIndex.");
                    return;
                }

                try
                {
                    byte[] imgBytes;
                    string contentType;
                    int imgStatus;
                    string errCode;
                    string errMsg;
                    if (!driveService.ReadPageBytes(fileId, pageIndex, out imgBytes, out contentType, out imgStatus, out errCode, out errMsg))
                    {
                        WriteError(resp, imgStatus, errCode ?? "PAGE_ERROR", errMsg ?? "Could not load page.");
                        return;
                    }

                    resp.Headers["Cache-Control"] = "private, max-age=3600";
                    resp.Headers.Remove("Pragma");
                    resp.StatusCode = 200;
                    resp.ContentType = contentType;
                    resp.ContentLength64 = imgBytes.Length;
                    using (Stream output = resp.OutputStream)
                    {
                        output.Write(imgBytes, 0, imgBytes.Length);
                    }
                    resp.Close();
                    return;
                }
                catch (ArgumentException ex)
                {
                    WriteError(resp, 400, "INVALID_REQUEST", ex.Message);
                    return;
                }
                catch (Exception ex)
                {
                    WriteError(resp, 502, "DRIVE_ERROR", ex.Message);
                    return;
                }
            }

            if (method == "GET" && path == "/sync/handshake")
            {
                if (!IsHandshakeOriginAllowed(origin))
                {
                    WriteError(resp, 403, "ORIGIN_NOT_ALLOWED", "Origin not allowed.");
                    return;
                }

                Dictionary<string, object> handshake = new Dictionary<string, object>();
                handshake["ok"] = true;
                handshake["apiBase"] = Program.SyncApiBase;
                handshake["token"] = sessionToken;
                handshake["version"] = Program.AppVersion;
                handshake["build"] = Program.AppBuild;
                handshake["suwayomiVersion"] = Program.SuwayomiVersion;
                WriteJson(resp, 200, handshake);
                return;
            }

            string providedToken = req.Headers["X-Meowmi-Token"];
            if (!BridgeHelper.FixedTimeEquals(providedToken, sessionToken))
            {
                WriteError(resp, 403, "INVALID_TOKEN", "Invalid or missing token.");
                return;
            }

            if (method == "GET" && path == "/sync/status")
            {
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = true;
                payload["status"] = syncService.GetStatusSnapshot();
                WriteJson(resp, 200, payload);
                return;
            }

            if (method == "POST" && path == "/sync/credentials")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                if (body == null)
                {
                    Dictionary<string, object> bad = new Dictionary<string, object>();
                    bad["ok"] = false;
                    bad["code"] = "INVALID_JSON";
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
                if (!res.Ok && !string.IsNullOrEmpty(res.Code)) payload["code"] = res.Code;
                if (!res.Ok) payload["error"] = res.Error;
                payload["status"] = res.Status;
                WriteJson(resp, res.HttpStatus, payload);
                return;
            }

            if (method == "POST" && path == "/sync/login")
            {
                SyncCommandResult res = syncService.RunBridgeCommand("login");
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = res.Ok;
                if (!res.Ok && !string.IsNullOrEmpty(res.Code)) payload["code"] = res.Code;
                if (!res.Ok) payload["error"] = res.Error;
                payload["status"] = res.Status;
                WriteJson(resp, res.HttpStatus, payload);
                return;
            }

            if (method == "POST" && path == "/sync/run")
            {
                SyncCommandResult res = syncService.RunBridgeCommand("sync");
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = res.Ok;
                if (!res.Ok && !string.IsNullOrEmpty(res.Code)) payload["code"] = res.Code;
                if (!res.Ok) payload["error"] = res.Error;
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
                    bad["code"] = "INVALID_JSON";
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

            if (method == "POST" && path == "/sync/settings")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                if (body == null)
                {
                    Dictionary<string, object> bad = new Dictionary<string, object>();
                    bad["ok"] = false;
                    bad["code"] = "INVALID_JSON";
                    bad["error"] = "Invalid JSON payload.";
                    bad["status"] = syncService.GetStatusSnapshot();
                    WriteJson(resp, 400, bad);
                    return;
                }

                bool? backupChapters = null;
                bool? deleteOnLocalDelete = null;
                if (body.ContainsKey("backupDownloadedChapters") && body["backupDownloadedChapters"] != null)
                {
                    if (!(body["backupDownloadedChapters"] is bool))
                    {
                        Dictionary<string, object> bad = new Dictionary<string, object>();
                        bad["ok"] = false;
                        bad["code"] = "INVALID_JSON";
                        bad["error"] = "Expected boolean field 'backupDownloadedChapters'.";
                        bad["status"] = syncService.GetStatusSnapshot();
                        WriteJson(resp, 400, bad);
                        return;
                    }
                    backupChapters = (bool)body["backupDownloadedChapters"];
                }
                if (body.ContainsKey("deleteDriveBackupOnLocalDelete") && body["deleteDriveBackupOnLocalDelete"] != null)
                {
                    if (!(body["deleteDriveBackupOnLocalDelete"] is bool))
                    {
                        Dictionary<string, object> bad = new Dictionary<string, object>();
                        bad["ok"] = false;
                        bad["code"] = "INVALID_JSON";
                        bad["error"] = "Expected boolean field 'deleteDriveBackupOnLocalDelete'.";
                        bad["status"] = syncService.GetStatusSnapshot();
                        WriteJson(resp, 400, bad);
                        return;
                    }
                    deleteOnLocalDelete = (bool)body["deleteDriveBackupOnLocalDelete"];
                }

                SyncCommandResult res = syncService.UpdateSyncSettings(backupChapters, deleteOnLocalDelete);
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = res.Ok;
                if (!res.Ok && !string.IsNullOrEmpty(res.Code)) payload["code"] = res.Code;
                if (!res.Ok) payload["error"] = res.Error;
                payload["status"] = res.Status;
                WriteJson(resp, res.HttpStatus, payload);
                return;
            }

            if (driveService != null && method == "GET" && path == "/drive/library")
            {
                try
                {
                    string folderId = GetQueryValue(query, "folderId");
                    Dictionary<string, object> payload = driveService.ListLibrary(folderId);
                    WriteJson(resp, 200, payload);
                    return;
                }
                catch (ArgumentException ex)
                {
                    WriteError(resp, 400, "INVALID_REQUEST", ex.Message);
                    return;
                }
                catch (Exception ex)
                {
                    WriteError(resp, 502, "DRIVE_ERROR", ex.Message);
                    return;
                }
            }

            if (driveService != null && method == "GET" && path == "/drive/manga")
            {
                try
                {
                    string mangaKey = GetQueryValue(query, "mangaKey");
                    string title = GetQueryValue(query, "title");
                    Dictionary<string, object> payload = driveService.GetMangaChapters(mangaKey, title);
                    WriteJson(resp, 200, payload);
                    return;
                }
                catch (ArgumentException ex)
                {
                    WriteError(resp, 400, "INVALID_REQUEST", ex.Message);
                    return;
                }
                catch (Exception ex)
                {
                    WriteError(resp, 502, "DRIVE_ERROR", ex.Message);
                    return;
                }
            }

            if (driveService != null && method == "GET" && path == "/drive/chapter/pages")
            {
                try
                {
                    Dictionary<string, object> payload = driveService.ResolveChapterPages(
                        GetQueryValue(query, "fileId"),
                        GetQueryValue(query, "mangaKey"),
                        GetQueryValue(query, "chapterUrl"),
                        GetQueryValue(query, "title"),
                        GetQueryValue(query, "chapterName"),
                        GetQueryValue(query, "chapterNum"),
                        sessionToken);
                    WriteJson(resp, 200, payload);
                    return;
                }
                catch (ArgumentException ex)
                {
                    WriteError(resp, 400, "INVALID_REQUEST", ex.Message);
                    return;
                }
                catch (Exception ex)
                {
                    WriteError(resp, 502, "DRIVE_ERROR", ex.Message);
                    return;
                }
            }

            if (driveService != null && method == "POST" && path == "/drive/chapter/delete")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                if (body == null)
                {
                    WriteError(resp, 400, "INVALID_JSON", "Invalid JSON payload.");
                    return;
                }
                string fileId = body.ContainsKey("fileId") && body["fileId"] != null
                    ? Convert.ToString(body["fileId"]) : "";
                string chapterHash = body.ContainsKey("chapterHash") && body["chapterHash"] != null
                    ? Convert.ToString(body["chapterHash"]) : "";

                if (string.IsNullOrWhiteSpace(fileId) && string.IsNullOrWhiteSpace(chapterHash))
                {
                    WriteError(resp, 400, "INVALID_REQUEST", "Expected 'fileId' or 'chapterHash'.");
                    return;
                }

                try
                {
                    bool deleted = driveService.DeleteChapter(fileId, chapterHash);
                    Dictionary<string, object> payload = new Dictionary<string, object>();
                    payload["ok"] = true;
                    payload["deleted"] = deleted;
                    WriteJson(resp, 200, payload);
                    return;
                }
                catch (ArgumentException ex)
                {
                    WriteError(resp, 400, "INVALID_REQUEST", ex.Message);
                    return;
                }
                catch (Exception ex)
                {
                    WriteError(resp, 502, "DRIVE_ERROR", ex.Message);
                    return;
                }
            }

            if (method == "POST" && path == "/drive/chapter/backup")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                int chapterId;
                if (body == null || !body.ContainsKey("chapterId") || !TryGetPositiveInt(body["chapterId"], out chapterId))
                {
                    WriteError(resp, 400, "INVALID_JSON", "Expected positive integer field 'chapterId'.");
                    return;
                }

                SyncCommandResult res = syncService.RunDriveBackupChapter(chapterId);
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = res.Ok;
                if (!res.Ok && !string.IsNullOrEmpty(res.Code)) payload["code"] = res.Code;
                if (!res.Ok) payload["error"] = res.Error;
                payload["summary"] = res.Summary ?? "";
                payload["status"] = res.Status;
                WriteJson(resp, res.HttpStatus, payload);
                return;
            }

            if (method == "POST" && path == "/sync/logout")
            {
                SyncCommandResult res = syncService.Logout();
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = res.Ok;
                if (!res.Ok && !string.IsNullOrEmpty(res.Code)) payload["code"] = res.Code;
                if (!res.Ok) payload["error"] = res.Error;
                payload["status"] = res.Status;
                WriteJson(resp, res.HttpStatus, payload);
                return;
            }

            if (updateService != null && method == "GET" && path == "/update/status")
            {
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = true;
                payload["update"] = updateService.GetStatusSnapshot();
                WriteJson(resp, 200, payload);
                return;
            }

            if (updateService != null && method == "POST" && path == "/update/check")
            {
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = true;
                payload["update"] = updateService.CheckForUpdates();
                WriteJson(resp, 200, payload);
                return;
            }

            if (updateService != null && method == "POST" && path == "/update/install")
            {
                string code;
                string errMsg;
                bool started = updateService.StartInstall(out code, out errMsg);
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = started;
                if (!started)
                {
                    payload["code"] = code ?? "UPDATE_FAILED";
                    payload["error"] = errMsg ?? "Could not start update.";
                }
                payload["update"] = updateService.GetStatusSnapshot();
                int httpStatus = started ? 200 : (code == "UPDATE_BUSY" ? 409 : 400);
                WriteJson(resp, httpStatus, payload);
                return;
            }

            if (updateService != null && method == "POST" && path == "/update/cancel")
            {
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = true;
                payload["update"] = updateService.CancelInstall();
                WriteJson(resp, 200, payload);
                return;
            }

            WriteError(resp, 404, "NOT_FOUND", "Endpoint not found.");
        }

        private static Dictionary<string, string> ParseQueryString(string query)
        {
            Dictionary<string, string> map = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
            if (string.IsNullOrEmpty(query)) return map;
            string trimmed = query.StartsWith("?") ? query.Substring(1) : query;
            if (trimmed.Length == 0) return map;

            string[] parts = trimmed.Split(new char[] { '&' }, StringSplitOptions.RemoveEmptyEntries);
            for (int i = 0; i < parts.Length; i++)
            {
                string part = parts[i];
                int eq = part.IndexOf('=');
                string rawKey = eq >= 0 ? part.Substring(0, eq) : part;
                string rawVal = eq >= 0 ? part.Substring(eq + 1) : "";
                try
                {
                    string key = Uri.UnescapeDataString(rawKey.Replace('+', ' '));
                    string val = Uri.UnescapeDataString(rawVal.Replace('+', ' '));
                    if (key.Length > 0) map[key] = val;
                }
                catch { }
            }
            return map;
        }

        private static string GetQueryValue(Dictionary<string, string> query, string key)
        {
            string val;
            if (query != null && query.TryGetValue(key, out val))
            {
                return val ?? "";
            }
            return "";
        }

        private static bool TryGetPositiveInt(object value, out int result)
        {
            result = 0;
            if (value == null) return false;
            try
            {
                if (value is int)
                {
                    int v = (int)value;
                    if (v > 0) { result = v; return true; }
                    return false;
                }
                if (value is long)
                {
                    long v = (long)value;
                    if (v > 0 && v <= int.MaxValue) { result = (int)v; return true; }
                    return false;
                }
                if (value is double)
                {
                    double v = (double)value;
                    if (v > 0 && v <= int.MaxValue && Math.Abs(v - Math.Round(v)) < 0.00001)
                    {
                        result = (int)Math.Round(v);
                        return true;
                    }
                    return false;
                }
                int parsed;
                if (int.TryParse(Convert.ToString(value, CultureInfo.InvariantCulture), NumberStyles.Integer, CultureInfo.InvariantCulture, out parsed) && parsed > 0)
                {
                    result = parsed;
                    return true;
                }
            }
            catch { }
            return false;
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

        private void WriteError(HttpListenerResponse resp, int statusCode, string code, string message)
        {
            Dictionary<string, object> err = new Dictionary<string, object>();
            err["ok"] = false;
            err["code"] = code;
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
        private readonly Action releaseMutex;

        private Control uiMarshal;
        private SplashForm splash;
        private NotifyIcon trayIcon;
        private ToolStripMenuItem updateMenuItem;
        private SyncService syncService;
        private AppUpdateService updateService;
        private DriveLibraryService driveService;
        private SyncHttpServer httpServer;
        private System.Threading.Timer startupUpdateTimer;
        private Process suwayomiProcess;
        private volatile bool isQuitting;

        public LauncherAppContext(Action releaseMutex)
        {
            this.releaseMutex = releaseMutex;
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

            // Force a persistent UI-thread HWND so PostToUi always marshals cleanly after splash closes.
            uiMarshal = new Control();
            IntPtr marshalHandle = uiMarshal.Handle;
            if (marshalHandle == IntPtr.Zero)
            {
                BridgeHelper.Log("Warning: UI marshal handle was not created.");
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
            updateMenuItem = new ToolStripMenuItem("Check for Updates", null, delegate { TriggerTrayUpdate(); });
            menu.Items.Add(updateMenuItem);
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

                // 2. Extract embedded custom editorial WebUI.
                bool webUiReady = BridgeHelper.ExtractWebUiResource(suwayomiDir);
                if (!webUiReady)
                {
                    throw new InvalidOperationException("Embedded TachiMeowmi WebUI files could not be extracted.");
                }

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

                // 4. Start locked-down loopback Sync/Update HTTP API on 127.0.0.1:4568
                //    and write sync-config.json BEFORE Suwayomi/Jetty starts so it never caches a stale token.
                string sessionToken = BridgeHelper.GenerateSessionToken();
                syncService = new SyncService();
                updateService = new AppUpdateService(Application.ExecutablePath, RestartWithNewExecutable);
                updateService.StatusChanged += OnUpdateStatusChanged;
                driveService = new DriveLibraryService();

                StartHttpServerWithRetry(sessionToken);

                // Write sync-config.json ONLY after httpServer.Start() succeeded.
                BridgeHelper.WriteSyncConfig(suwayomiDir, sessionToken);

                // 5. Start Suwayomi-Server silently with CUSTOM WebUI and wait up to 45s.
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

                // 6. Schedule non-blocking background update check ~15 seconds after startup.
                startupUpdateTimer = new System.Threading.Timer(OnStartupUpdateTimer, null, 15000, Timeout.Infinite);

                // 7. Open standalone Reader window, close splash, stay quietly in tray.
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
                BridgeHelper.Log("Startup failed: " + ex.Message);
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

        private void StartHttpServerWithRetry(string sessionToken)
        {
            Exception lastError = null;
            for (int attempt = 1; attempt <= 2; attempt++)
            {
                SyncHttpServer server = new SyncHttpServer(
                    Program.SyncApiPrefix, sessionToken, syncService, updateService, driveService);
                try
                {
                    server.Start();
                    httpServer = server;
                    return;
                }
                catch (Exception ex)
                {
                    lastError = ex;
                    BridgeHelper.Log(
                        "Failed to bind local bridge API on " + Program.SyncApiPrefix +
                        " (attempt " + attempt + "/2): " + ex.Message);
                    server.Dispose();
                    if (attempt < 2)
                    {
                        Thread.Sleep(750);
                    }
                }
            }
            throw new InvalidOperationException(
                "Could not start the local bridge server on " + Program.SyncApiBase + ". " +
                "Another TachiMeowmi instance may be using port 4568. Details: " +
                (lastError != null ? lastError.Message : "Unknown error."));
        }

        private void OnStartupUpdateTimer(object state)
        {
            if (isQuitting || updateService == null) return;
            try
            {
                Dictionary<string, object> snap = updateService.CheckForUpdates();
                string st = snap.ContainsKey("state") ? Convert.ToString(snap["state"]) : "";
                string ver = snap.ContainsKey("latestVersion") ? Convert.ToString(snap["latestVersion"]) : "";
                if (string.Equals(st, "available", StringComparison.Ordinal) && !string.IsNullOrEmpty(ver))
                {
                    ShowTrayNotice(
                        "TachiMeowmi v" + ver + " is available. Click 'Update to v" + ver + "' in the tray menu or More.",
                        ToolTipIcon.Info);
                }
            }
            catch (Exception ex)
            {
                BridgeHelper.Log("Background update check failed: " + ex.Message);
            }
        }

        private void OnUpdateStatusChanged(Dictionary<string, object> snap)
        {
            if (isQuitting || updateMenuItem == null) return;
            string st = snap.ContainsKey("state") ? Convert.ToString(snap["state"]) : "";
            string ver = snap.ContainsKey("latestVersion") ? Convert.ToString(snap["latestVersion"]) : "";
            string label;
            if (string.Equals(st, "available", StringComparison.Ordinal) && !string.IsNullOrEmpty(ver))
            {
                label = "Update to v" + ver;
            }
            else if (string.Equals(st, "downloading", StringComparison.Ordinal) ||
                     string.Equals(st, "verifying", StringComparison.Ordinal) ||
                     string.Equals(st, "installing", StringComparison.Ordinal) ||
                     string.Equals(st, "restarting", StringComparison.Ordinal))
            {
                label = "Updating...";
            }
            else
            {
                label = "Check for Updates";
            }

            PostToUi(delegate
            {
                if (updateMenuItem != null && !isQuitting)
                {
                    updateMenuItem.Text = label;
                }
            });
        }

        private void TriggerTrayUpdate()
        {
            if (updateService == null) return;
            Dictionary<string, object> snap = updateService.GetStatusSnapshot();
            string st = snap.ContainsKey("state") ? Convert.ToString(snap["state"]) : "";
            string ver = snap.ContainsKey("latestVersion") ? Convert.ToString(snap["latestVersion"]) : "";

            if (string.Equals(st, "available", StringComparison.Ordinal))
            {
                string code;
                string err;
                if (updateService.StartInstall(out code, out err))
                {
                    ShowTrayNotice("Downloading TachiMeowmi v" + ver + "...", ToolTipIcon.Info);
                }
                else
                {
                    ShowTrayNotice(err ?? "Could not start update.", ToolTipIcon.Warning);
                }
                return;
            }

            if (string.Equals(st, "checking", StringComparison.Ordinal) ||
                string.Equals(st, "downloading", StringComparison.Ordinal) ||
                string.Equals(st, "verifying", StringComparison.Ordinal) ||
                string.Equals(st, "installing", StringComparison.Ordinal) ||
                string.Equals(st, "restarting", StringComparison.Ordinal))
            {
                return;
            }

            ThreadPool.QueueUserWorkItem(delegate
            {
                Dictionary<string, object> after = updateService.CheckForUpdates();
                string afterState = after.ContainsKey("state") ? Convert.ToString(after["state"]) : "";
                string afterVer = after.ContainsKey("latestVersion") ? Convert.ToString(after["latestVersion"]) : "";
                string msg = after.ContainsKey("statusText") ? Convert.ToString(after["statusText"]) : "";
                if (string.Equals(afterState, "available", StringComparison.Ordinal) && !string.IsNullOrEmpty(afterVer))
                {
                    ShowTrayNotice("Update available: v" + afterVer + ". Click 'Update to v" + afterVer + "' to install.", ToolTipIcon.Info);
                }
                else if (string.Equals(afterState, "error", StringComparison.Ordinal))
                {
                    ShowTrayNotice(!string.IsNullOrEmpty(msg) ? msg : "Update check failed.", ToolTipIcon.Warning);
                }
                else
                {
                    ShowTrayNotice(!string.IsNullOrEmpty(msg) ? msg : "You're up to date.", ToolTipIcon.Info);
                }
            });
        }

        private void RestartWithNewExecutable(string exePath)
        {
            PostToUi(delegate
            {
                if (isQuitting) return;

                // Release single-instance mutex on the owning UI thread BEFORE launching the updated process.
                if (releaseMutex != null)
                {
                    releaseMutex();
                }

                try
                {
                    int currentPid = Process.GetCurrentProcess().Id;
                    ProcessStartInfo psi = new ProcessStartInfo();
                    psi.FileName = exePath;
                    psi.Arguments = "--wait-pid " + currentPid;
                    psi.WorkingDirectory = Path.GetDirectoryName(exePath);
                    psi.UseShellExecute = false;
                    Process.Start(psi);
                }
                catch (Exception ex)
                {
                    BridgeHelper.Log("Failed to launch updated executable: " + ex.Message);
                }

                Quit();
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
            if (!BridgeHelper.HasValidTokens())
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
            Control marshal = uiMarshal;
            if (marshal != null && marshal.IsHandleCreated && !marshal.IsDisposed)
            {
                try
                {
                    if (!marshal.InvokeRequired)
                    {
                        action();
                    }
                    else
                    {
                        marshal.BeginInvoke(action);
                    }
                    return;
                }
                catch { }
            }

            if (isQuitting) return;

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

            action();
        }

        private void Quit()
        {
            Control marshal = uiMarshal;
            if (marshal != null && marshal.IsHandleCreated && !marshal.IsDisposed && marshal.InvokeRequired)
            {
                PostToUi(delegate { Quit(); });
                return;
            }

            if (isQuitting) return;
            isQuitting = true;

            CloseSplash();

            if (startupUpdateTimer != null)
            {
                startupUpdateTimer.Dispose();
                startupUpdateTimer = null;
            }
            if (httpServer != null)
            {
                httpServer.Dispose();
                httpServer = null;
            }
            if (updateService != null)
            {
                updateService.StatusChanged -= OnUpdateStatusChanged;
                updateService.Dispose();
                updateService = null;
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
            if (uiMarshal != null)
            {
                try { uiMarshal.Dispose(); } catch { }
                uiMarshal = null;
            }

            ExitThread();
            Application.Exit();
        }
    }
}
