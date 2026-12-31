using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Globalization;
using System.IO;
using System.IO.Compression;
using System.Net;
using System.Net.WebSockets;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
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
            using (ReaderActivation activation = new ReaderActivation(SingleInstanceMutexName + ".OpenReader"))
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
                        activation.Send();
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
                    DesktopDependencies.Register();
                    bool external = Array.Exists(args ?? new string[0], delegate(string arg)
                    {
                        return string.Equals(arg, "--external-reader", StringComparison.OrdinalIgnoreCase);
                    });
                    Application.Run(new LauncherAppContext(releaseMutex, activation, external));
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

            DateTime webUiStamp = new DateTime(2026, 12, 28, 11, 15, 19, DateTimeKind.Utc);
            if (!BridgeHelper.IsEngineOlderThanWebUi(webUiStamp.AddHours(-2), webUiStamp))
                errors.Add("An engine started before the web UI was installed should be restarted");
            if (BridgeHelper.IsEngineOlderThanWebUi(webUiStamp.AddSeconds(1), webUiStamp) ||
                BridgeHelper.IsEngineOlderThanWebUi(webUiStamp, webUiStamp))
                errors.Add("An engine started after the web UI was installed should be kept");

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

            // Browser launch args checks (offline)
            string testProfileDir = @"C:\Users\Test\AppData\Local\TachiMeowmi\browser-profile";
            string testLaunchArgs = BridgeHelper.BuildBrowserLaunchArgs("http://127.0.0.1:4567", testProfileDir);
            if (testLaunchArgs.IndexOf("--user-data-dir=\"" + testProfileDir + "\"", StringComparison.Ordinal) < 0)
                errors.Add("BuildBrowserLaunchArgs missing --user-data-dir: " + testLaunchArgs);
            if (testLaunchArgs.IndexOf("--class=TachiMeowmi", StringComparison.Ordinal) < 0)
                errors.Add("BuildBrowserLaunchArgs missing --class=TachiMeowmi: " + testLaunchArgs);
            if (testLaunchArgs.IndexOf("--app=http://127.0.0.1:4567", StringComparison.Ordinal) < 0)
                errors.Add("BuildBrowserLaunchArgs missing --app=: " + testLaunchArgs);

            // BuildBackupStatus shape checks (offline)
            Dictionary<string, object> sampleBackupStatus = SyncService.BuildBackupStatus(
                true, 12, 5, 2, "Berserk", "Ch. 1", "Backing up 2 of 5", "", "2026-01-01T00:00:00Z", true, true);
            string[] expectedBackupKeys = new string[]
            {
                "isRunning", "backedUpCount", "totalQueued", "completedCount",
                "currentTitle", "currentChapter", "statusText", "lastError",
                "lastCompletedAt", "hasDriveFileScope", "backupDownloadedChapters"
            };
            for (int i = 0; i < expectedBackupKeys.Length; i++)
            {
                if (!sampleBackupStatus.ContainsKey(expectedBackupKeys[i]))
                    errors.Add("BuildBackupStatus missing key: " + expectedBackupKeys[i]);
            }
            if (!(sampleBackupStatus["isRunning"] is bool) || !(bool)sampleBackupStatus["isRunning"] ||
                !(sampleBackupStatus["backedUpCount"] is int) || (int)sampleBackupStatus["backedUpCount"] != 12 ||
                !(sampleBackupStatus["totalQueued"] is int) || (int)sampleBackupStatus["totalQueued"] != 5 ||
                !(sampleBackupStatus["completedCount"] is int) || (int)sampleBackupStatus["completedCount"] != 2 ||
                !string.Equals(Convert.ToString(sampleBackupStatus["currentTitle"]), "Berserk", StringComparison.Ordinal) ||
                !string.Equals(Convert.ToString(sampleBackupStatus["currentChapter"]), "Ch. 1", StringComparison.Ordinal))
            {
                errors.Add("BuildBackupStatus field values mismatch");
            }

            // Synopsis sanitization checks (offline)
            string rawSynopsis =
                "<p>[b]Guts[/b], a former mercenary &amp; lone swordsman, travels a dark world.<br/>" +
                "[i]See [url=https://example.com]details[/url] &quot;here&quot; &#39;now&#39;.[/i]</p>\n\n" +
                "[Written by MAL Rewrite]  ";
            string cleanedSynopsis = SynopsisService.SanitizeSynopsis(rawSynopsis);
            if (cleanedSynopsis.IndexOf("<p>", StringComparison.OrdinalIgnoreCase) >= 0 ||
                cleanedSynopsis.IndexOf("[b]", StringComparison.OrdinalIgnoreCase) >= 0 ||
                cleanedSynopsis.IndexOf("[/url]", StringComparison.OrdinalIgnoreCase) >= 0 ||
                cleanedSynopsis.IndexOf("MAL Rewrite", StringComparison.OrdinalIgnoreCase) >= 0 ||
                cleanedSynopsis.IndexOf("&amp;", StringComparison.OrdinalIgnoreCase) >= 0)
            {
                errors.Add("SanitizeSynopsis left markup/entities/rewrite tag: " + cleanedSynopsis);
            }
            if (cleanedSynopsis.IndexOf("Guts, a former mercenary & lone swordsman", StringComparison.Ordinal) < 0 ||
                cleanedSynopsis.IndexOf("See details \"here\" 'now'.", StringComparison.Ordinal) < 0)
            {
                errors.Add("SanitizeSynopsis altered text unexpectedly: " + cleanedSynopsis);
            }

            // Title similarity matching checks (offline)
            double simScore;
            if (!SynopsisService.IsStrictTitleMatch("Berserk", "Berserk", out simScore) || simScore < 0.99)
                errors.Add("IsStrictTitleMatch should accept exact match");
            if (!SynopsisService.IsStrictTitleMatch("Kaguya-sama: Love is War", "Kaguya-sama: Love Is War", out simScore))
                errors.Add("IsStrictTitleMatch should accept case/punctuation match");
            if (!SynopsisService.IsStrictTitleMatch("Spy x Family", "SPY\u00D7FAMILY", out simScore))
                errors.Add("IsStrictTitleMatch should accept multiplication sign match");
            if (!SynopsisService.IsStrictTitleMatch("Fullmetal Alchemist", "Full Metal Alchemist", out simScore))
                errors.Add("IsStrictTitleMatch should accept spaceless match");
            if (SynopsisService.IsStrictTitleMatch("Berserk", "Berserk of Gluttony", out simScore))
                errors.Add("IsStrictTitleMatch should reject Berserk vs Berserk of Gluttony");
            if (SynopsisService.IsStrictTitleMatch("Solo Leveling", "Solo Leveling: Ragnarok", out simScore))
                errors.Add("IsStrictTitleMatch should reject Solo Leveling vs Solo Leveling: Ragnarok");
            if (SynopsisService.IsStrictTitleMatch("Jujutsu Kaisen", "Jujutsu Kaisen 0", out simScore))
                errors.Add("IsStrictTitleMatch should reject Jujutsu Kaisen vs Jujutsu Kaisen 0");
            if (SynopsisService.IsStrictTitleMatch("Naruto", "Boruto", out simScore))
                errors.Add("IsStrictTitleMatch should reject Naruto vs Boruto");

            // PanelBookmarkStore CRUD checks (offline in temp dir)
            string bmTempDir = Path.Combine(BridgeHelper.GetTempDir(), "tachimeowmi-selftest-bm-" + Guid.NewGuid().ToString("N"));
            try
            {
                Directory.CreateDirectory(bmTempDir);
                string bmFile = Path.Combine(bmTempDir, "panel_bookmarks.json");
                string mockSyncDir = Path.Combine(bmTempDir, "sync-state");
                Directory.CreateDirectory(mockSyncDir);
                string mockSnapPath = Path.Combine(mockSyncDir, "sync_snapshot.json");
                string mockSnapJson =
                    "{\"panelBookmarks\":[{\"bookmarkKey\":\"123|/m/1|/c/1|4|1700000000000\"," +
                    "\"source\":123,\"mangaUrl\":\"/m/1\",\"chapterUrl\":\"/c/1\",\"pageIndex\":4," +
                    "\"mangaTitle\":\"Synced Manga\",\"chapterTitle\":\"Ch. 1\",\"note\":\"From Drive\",\"createdAt\":1700000000000}]}";
                File.WriteAllText(mockSnapPath, mockSnapJson, new UTF8Encoding(false));

                PanelBookmarkStore store = new PanelBookmarkStore(bmFile, mockSyncDir);
                Dictionary<string, object> addInput1 = new Dictionary<string, object>();
                addInput1["mangaId"] = 42;
                addInput1["mangaKey"] = "100|/manga/berserk";
                addInput1["mangaTitle"] = "Berserk";
                addInput1["chapterId"] = 99;
                addInput1["chapterUrl"] = "/ch/1";
                addInput1["chapterName"] = "Chapter 1";
                addInput1["pageIndex"] = 7;
                addInput1["note"] = "Iconic panel";
                Dictionary<string, object> added1 = store.Add(addInput1);
                string addedId1 = added1 != null && added1.ContainsKey("id") ? Convert.ToString(added1["id"]) : "";
                if (string.IsNullOrEmpty(addedId1))
                    errors.Add("PanelBookmarkStore.Add did not generate an id");

                Dictionary<string, object> addInput2 = new Dictionary<string, object>();
                addInput2["mangaKey"] = "100|/manga/vagabond";
                addInput2["mangaTitle"] = "Vagabond";
                addInput2["chapterUrl"] = "/ch/2";
                addInput2["chapterName"] = "Chapter 2";
                addInput2["pageIndex"] = 12;
                addInput2["note"] = "";
                Dictionary<string, object> added2 = store.Add(addInput2);
                string addedId2 = added2 != null && added2.ContainsKey("id") ? Convert.ToString(added2["id"]) : "";

                // Reload via a fresh store instance to confirm atomic persistence & read-only sync merge
                PanelBookmarkStore reloaded = new PanelBookmarkStore(bmFile, mockSyncDir);
                List<Dictionary<string, object>> listed = reloaded.List();
                if (listed.Count != 3)
                    errors.Add("PanelBookmarkStore.List expected 3 bookmarks (2 local + 1 merged), got " + listed.Count);

                reloaded.Delete(addedId1);
                List<Dictionary<string, object>> afterDelete = reloaded.List();
                if (afterDelete.Count != 2)
                    errors.Add("PanelBookmarkStore.Delete expected 2 remaining bookmarks, got " + afterDelete.Count);
                bool stillHasDeleted = false;
                bool hasSecond = false;
                for (int i = 0; i < afterDelete.Count; i++)
                {
                    string curId = Convert.ToString(afterDelete[i]["id"]);
                    if (string.Equals(curId, addedId1, StringComparison.Ordinal)) stillHasDeleted = true;
                    if (string.Equals(curId, addedId2, StringComparison.Ordinal)) hasSecond = true;
                }
                if (stillHasDeleted || !hasSecond)
                    errors.Add("PanelBookmarkStore.Delete did not remove target bookmark cleanly");

                // Ensure mock sync file was never modified
                string afterSnapJson = File.ReadAllText(mockSnapPath, Encoding.UTF8);
                if (!string.Equals(afterSnapJson, mockSnapJson, StringComparison.Ordinal))
                    errors.Add("PanelBookmarkStore must not modify Drive sync files");
            }
            catch (Exception ex)
            {
                errors.Add("PanelBookmarkStore self-test threw: " + ex.Message);
            }
            finally
            {
                try
                {
                    if (Directory.Exists(bmTempDir))
                        Directory.Delete(bmTempDir, true);
                }
                catch { }
            }

            // <mangadex-selfcheck>
            // ACCT-003 MangaDex Follows: the rules, Windows' data protection and one sign-in against a
            // stand-in server. Offline, made-up values only, and nothing outside a temporary folder.
            string mdTempDir = Path.Combine(BridgeHelper.GetTempDir(), "tachimeowmi-selftest-md-" + Guid.NewGuid().ToString("N"));
            try
            {
                Directory.CreateDirectory(mdTempDir);
                if (MangaDexService.NormalizeId("11111111-1111-4111-8111-11111111111A") != "11111111-1111-4111-8111-11111111111a")
                    errors.Add("MangaDex NormalizeId should lower-case a valid id");
                if (MangaDexService.NormalizeId("/manga/11111111-1111-4111-8111-111111111111") != null)
                    errors.Add("MangaDex NormalizeId should refuse anything that is not exactly an id");
                if (!MangaDexService.ShouldSendAuth("https://api.mangadex.org/manga/status") ||
                    !MangaDexService.ShouldSendAuth(MangaDexService.TokenUrl))
                    errors.Add("MangaDex ShouldSendAuth should allow the API and sign-in hosts");
                foreach (string mdBad in new string[]
                {
                    "http://api.mangadex.org/",
                    "https://uploads.mangadex.org/covers/a/b.jpg",
                    "https://api.mangadex.org.evil.example/",
                    "https://api.mangadex.org@evil.example/"
                })
                {
                    if (MangaDexService.ShouldSendAuth(mdBad))
                        errors.Add("MangaDex ShouldSendAuth should refuse " + mdBad);
                }

                byte[] mdSealed = MangaDexProtection.Protect(Encoding.UTF8.GetBytes("selftest-made-up-value"));
                if (Encoding.UTF8.GetString(mdSealed).Contains("selftest-made-up-value"))
                    errors.Add("MangaDex protection should not leave the value readable");
                if (Encoding.UTF8.GetString(MangaDexProtection.Unprotect(mdSealed)) != "selftest-made-up-value")
                    errors.Add("MangaDex protection should return the value it was given");

                string mdStore = Path.Combine(mdTempDir, "mangadex-account.dat");
                List<string> mdCalls = new List<string>();
                MangaDexTransport mdFake = delegate(string mdMethod, string mdUrl, string mdBearer, string mdForm)
                {
                    mdCalls.Add(mdMethod + " " + mdUrl);
                    MangaDexHttpResult mdReply = new MangaDexHttpResult();
                    if (mdUrl == MangaDexService.TokenUrl)
                    {
                        mdReply.Status = 200;
                        mdReply.Body = "{\"access_token\":\"selftest-access\",\"refresh_token\":\"selftest-refresh\",\"expires_in\":900}";
                    }
                    else
                    {
                        mdReply.Status = 429;
                        mdReply.Body = "{}";
                    }
                    return mdReply;
                };
                MangaDexService mdService = new MangaDexService(mdStore, mdFake, 0);
                Dictionary<string, object> mdSignIn = mdService.SignIn(
                    "selftest-user", "selftest-password", "selftest-client", "selftest-secret");
                if (!(mdSignIn["ok"] is bool) || !(bool)mdSignIn["ok"])
                    errors.Add("MangaDex sign-in with a stand-in server should succeed");
                string mdOnDisk = File.Exists(mdStore) ? File.ReadAllText(mdStore) : "";
                if (!mdOnDisk.StartsWith("v1:", StringComparison.Ordinal))
                    errors.Add("MangaDex store should be written in its sealed form");
                string mdOpened = mdOnDisk.StartsWith("v1:", StringComparison.Ordinal)
                    ? Encoding.UTF8.GetString(MangaDexProtection.Unprotect(Convert.FromBase64String(mdOnDisk.Substring(3))))
                    : "";
                if (!mdOpened.Contains("selftest-refresh") || mdOpened.Contains("selftest-password") || mdOpened.Contains("selftest-user"))
                    errors.Add("MangaDex store should keep the refresh token and never the password or user name");
                mdCalls.Clear();
                Dictionary<string, object> mdLimited = mdService.FetchLibrary();
                string mdCode = mdLimited.ContainsKey("code") ? Convert.ToString(mdLimited["code"]) : "";
                if (mdCode != MangaDexService.CodeRateLimited || mdCalls.Count != 1)
                    errors.Add("MangaDex rate limit should be reported once and never retried");
                mdService.SignOut();
                if (File.Exists(mdStore))
                    errors.Add("MangaDex sign-out should remove the saved sign-in");
            }
            catch (Exception ex)
            {
                errors.Add("MangaDex Follows self-test threw: " + ex.Message);
            }
            finally
            {
                try
                {
                    if (Directory.Exists(mdTempDir))
                        Directory.Delete(mdTempDir, true);
                }
                catch { }
            }
            // </mangadex-selfcheck>

            // TagLookupService offline parser, normalizer, and orchestration checks
            try
            {
                // AniList: genres + tags filtered by !isMediaSpoiler && !isGeneralSpoiler && rank >= 55, rank desc
                Dictionary<string, object> aniMedia = new JavaScriptSerializer().Deserialize<Dictionary<string, object>>(
                    "{\"genres\":[\"Action\",\"Adventure\"],\"tags\":[" +
                    "{\"name\":\"Time Travel\",\"rank\":80,\"isMediaSpoiler\":false,\"isGeneralSpoiler\":false}," +
                    "{\"name\":\"Spoiler Plot\",\"rank\":99,\"isMediaSpoiler\":true,\"isGeneralSpoiler\":false}," +
                    "{\"name\":\"General Spoiler\",\"rank\":95,\"isMediaSpoiler\":false,\"isGeneralSpoiler\":true}," +
                    "{\"name\":\"Low Rank\",\"rank\":54,\"isMediaSpoiler\":false,\"isGeneralSpoiler\":false}," +
                    "{\"name\":\"Threshold Tag\",\"rank\":55,\"isMediaSpoiler\":false,\"isGeneralSpoiler\":false}," +
                    "{\"name\":\"Magic\",\"rank\":90,\"isMediaSpoiler\":false,\"isGeneralSpoiler\":false}," +
                    "{\"name\":\"adventure\",\"rank\":70,\"isMediaSpoiler\":false,\"isGeneralSpoiler\":false}" +
                    "]}");
                List<string> aniTags = TagLookupService.ExtractAniListTags(aniMedia);
                string[] expectedAni = new string[] { "Action", "Adventure", "Magic", "Time Travel", "Threshold Tag" };
                if (aniTags.Count != expectedAni.Length)
                {
                    errors.Add("TagLookupService AniList count mismatch: " + string.Join(",", aniTags.ToArray()));
                }
                else
                {
                    for (int i = 0; i < expectedAni.Length; i++)
                    {
                        if (!string.Equals(aniTags[i], expectedAni[i], StringComparison.Ordinal))
                        {
                            errors.Add("TagLookupService AniList tag[" + i + "] mismatch: " + aniTags[i]);
                            break;
                        }
                    }
                }

                // MangaUpdates: genres[].genre + top 12 categories with votes >= 3 sorted desc
                StringBuilder muCats = new StringBuilder();
                for (int c = 1; c <= 14; c++)
                {
                    if (muCats.Length > 0) muCats.Append(',');
                    muCats.Append("{\"category\":\"Cat ").Append(c).Append("\",\"votes\":").Append(c + 2).Append('}');
                }
                muCats.Append(",{\"category\":\"Low Vote\",\"votes\":2}");
                Dictionary<string, object> muRec = new JavaScriptSerializer().Deserialize<Dictionary<string, object>>(
                    "{\"genres\":[{\"genre\":\"Fantasy\"},{\"genre\":\"Drama &amp; Action\"}],\"categories\":[" + muCats + "]}");
                List<string> muTags = TagLookupService.ExtractMangaUpdatesTags(muRec);
                if (muTags.Count != 14 || muTags[0] != "Fantasy" || muTags[1] != "Drama & Action" ||
                    muTags[2] != "Cat 14" || muTags[13] != "Cat 3" || muTags.Contains("Cat 2") || muTags.Contains("Low Vote"))
                {
                    errors.Add("TagLookupService MangaUpdates extraction mismatch: " + string.Join(",", muTags.ToArray()));
                }

                // Jikan: genres, themes, demographics
                Dictionary<string, object> jikanData = new JavaScriptSerializer().Deserialize<Dictionary<string, object>>(
                    "{\"genres\":[{\"name\":\"Horror\"},{\"name\":\"Mystery\"}]," +
                    "\"themes\":[{\"name\":\"Psychological\"}]," +
                    "\"demographics\":[{\"name\":\"Seinen\"}]}");
                List<string> jikanTags = TagLookupService.ExtractJikanTags(jikanData);
                if (jikanTags.Count != 4 || jikanTags[0] != "Horror" || jikanTags[1] != "Mystery" ||
                    jikanTags[2] != "Psychological" || jikanTags[3] != "Seinen")
                {
                    errors.Add("TagLookupService Jikan extraction mismatch: " + string.Join(",", jikanTags.ToArray()));
                }

                // Case-insensitive dedup, trimming, dropping empty, cap at 24
                List<string> rawTagList = new List<string>();
                rawTagList.Add("  Action  ");
                rawTagList.Add("");
                rawTagList.Add("   ");
                rawTagList.Add(null);
                rawTagList.Add("action");
                for (int t = 1; t <= 30; t++) rawTagList.Add("Tag " + t);
                List<string> normTags = TagLookupService.NormalizeTags(rawTagList, TagLookupService.MaxTags);
                if (normTags.Count != 24 || normTags[0] != "Action" || normTags[1] != "Tag 1" || normTags[23] != "Tag 23")
                {
                    errors.Add("TagLookupService NormalizeTags dedup/cap mismatch: count=" + normTags.Count);
                }

                // Strategy test: direct IDs merge; title fallback stops once >= 5 rich tags found
                int jikanSearchCalls = 0;
                TagLookupService mockTags = new TagLookupService(delegate(string method, string url, string body)
                {
                    if (url == "https://graphql.anilist.co" && body != null && body.Contains("\"search\""))
                    {
                        return "{\"data\":{\"Page\":{\"media\":[{\"title\":{\"english\":\"Test Manga\"},\"synonyms\":[]," +
                               "\"genres\":[\"Action\",\"Sci-Fi\",\"Thriller\",\"Mystery\",\"Drama\"],\"tags\":[]}]}}}";
                    }
                    if (url.StartsWith("https://api.jikan.moe/", StringComparison.Ordinal))
                    {
                        jikanSearchCalls++;
                    }
                    return "{}";
                }, true);
                Dictionary<string, object> tagRes = mockTags.Lookup("Test Manga", 0, 0, 0);
                List<object> resTags = tagRes.ContainsKey("tags") ? tagRes["tags"] as List<object> : null;
                List<object> resSources = tagRes.ContainsKey("sources") ? tagRes["sources"] as List<object> : null;
                if (!(tagRes["ok"] is bool) || !(bool)tagRes["ok"] || !(bool)tagRes["found"] ||
                    resTags == null || resTags.Count != 5 ||
                    resSources == null || resSources.Count != 1 || Convert.ToString(resSources[0]) != "AniList" ||
                    jikanSearchCalls != 0)
                {
                    errors.Add("TagLookupService fallback should stop once >= 5 rich tags found");
                }
            }
            catch (Exception ex)
            {
                errors.Add("TagLookupService self-test threw: " + ex.Message);
            }

            // ReviewScoreService offline normalization, sanitization, matching, partial-failure, and cache checks
            string scoreTempDir = Path.Combine(BridgeHelper.GetTempDir(), "tachimeowmi-selftest-scores-" + Guid.NewGuid().ToString("N"));
            try
            {
                Directory.CreateDirectory(scoreTempDir);
                string scoreCachePath = Path.Combine(scoreTempDir, "review-scores-cache.json");

                // (1) Average calculation helper & unrated null invariant
                double? avg3 = ReviewScoreService.ComputeAverageScore(new double[] { 8.6, 8.72, 8.33 });
                if (!avg3.HasValue || Math.Abs(avg3.Value - 8.55) > 0.001)
                    errors.Add("ReviewScoreService average(8.6, 8.72, 8.33) expected 8.55, got " + (avg3.HasValue ? avg3.Value.ToString(CultureInfo.InvariantCulture) : "null"));
                double? avgEmpty = ReviewScoreService.ComputeAverageScore(new double[0]);
                if (avgEmpty.HasValue)
                    errors.Add("ReviewScoreService average of empty scores must be null, never 0");

                // (2) Review spoiler/HTML/markdown sanitization and 260-char clamp
                string rawReview = "Great pacing! ~!Major plot twist spoiler!~ <b>Must read</b> with **bold** art and [notes](https://example.com) and img220(https://example.com/a.jpg).\n\nSecond paragraph.";
                string cleanReview = ReviewScoreService.SanitizeReviewText(rawReview, ReviewScoreService.MaxReviewChars);
                if (cleanReview.IndexOf("spoiler", StringComparison.OrdinalIgnoreCase) >= 0 ||
                    cleanReview.IndexOf("~!", StringComparison.Ordinal) >= 0 ||
                    cleanReview.IndexOf("<b>", StringComparison.OrdinalIgnoreCase) >= 0 ||
                    cleanReview.IndexOf("**", StringComparison.Ordinal) >= 0 ||
                    cleanReview.IndexOf("img220", StringComparison.OrdinalIgnoreCase) >= 0 ||
                    cleanReview.IndexOf("https://example.com", StringComparison.OrdinalIgnoreCase) >= 0 ||
                    cleanReview.IndexOf("Great pacing!", StringComparison.Ordinal) < 0 ||
                    cleanReview.IndexOf("Second paragraph.", StringComparison.Ordinal) < 0)
                {
                    errors.Add("ReviewScoreService.SanitizeReviewText failed: " + cleanReview);
                }
                string longReview = new string('a', 150) + " " + new string('b', 150) + " " + new string('c', 150);
                string clampedReview = ReviewScoreService.SanitizeReviewText(longReview, ReviewScoreService.MaxReviewChars);
                if (clampedReview.Length > ReviewScoreService.MaxReviewChars || clampedReview.Length == 0)
                    errors.Add("ReviewScoreService.SanitizeReviewText failed to clamp length <= 260: len=" + clampedReview.Length);

                // (3) Full lookup with AniList + idMal fallback to Jikan + MangaUpdates + review + disk cache
                ReviewScoreService.ResetCircuitBreakers();
                int scoreCalls = 0;
                string sawJikanUrl = "";
                ReviewScoreService mockScores = new ReviewScoreService(
                    scoreCachePath,
                    delegate(string method, string url, string body)
                    {
                        Interlocked.Increment(ref scoreCalls);
                        if (url.Contains("graphql.anilist.co"))
                        {
                            return "{\"data\":{\"Page\":{\"media\":[" +
                                "{\"id\":999,\"idMal\":888,\"averageScore\":40,\"title\":{\"english\":\"Berserk of Gluttony\"},\"synonyms\":[]}," +
                                "{\"id\":30002,\"idMal\":2,\"averageScore\":86,\"meanScore\":85,\"popularity\":12340,\"siteUrl\":\"https://anilist.co/manga/30002\"," +
                                "\"title\":{\"english\":\"Berserk\",\"romaji\":\"Berserk\"},\"synonyms\":[]," +
                                "\"reviews\":{\"nodes\":[{\"id\":123,\"summary\":\"A dark fantasy ~!secret ending!~ masterpiece.\",\"score\":85,\"rating\":42,\"user\":{\"name\":\"reviewer1\"},\"siteUrl\":\"https://anilist.co/review/123\"}]}}" +
                                "]}}}";
                        }
                        if (url.Contains("api.jikan.moe"))
                        {
                            Interlocked.Exchange(ref sawJikanUrl, url);
                            return "{\"data\":{\"mal_id\":2,\"score\":8.72,\"scored_by\":54000,\"url\":\"https://myanimelist.net/manga/2\"}}";
                        }
                        if (url.Contains("api.mangaupdates.com"))
                        {
                            return "{\"results\":[{\"record\":{\"series_id\":99999,\"title\":\"Berserk\",\"bayesian_rating\":8.33,\"rating_votes\":920,\"url\":\"https://www.mangaupdates.com/series/abc\"}}]}";
                        }
                        return "{}";
                    },
                    true,
                    null);

                Dictionary<string, object> sRes = mockScores.Lookup("Berserk", null, 0, 0, 0, false);
                Dictionary<string, object> sData = sRes.ContainsKey("data") ? sRes["data"] as Dictionary<string, object> : null;
                if (!(sRes["ok"] is bool) || !(bool)sRes["ok"] || sData == null)
                {
                    errors.Add("ReviewScoreService lookup expected ok=true");
                }
                else
                {
                    object avgObj = sData.ContainsKey("averageScore") ? sData["averageScore"] : null;
                    double avgVal = avgObj != null ? Convert.ToDouble(avgObj, CultureInfo.InvariantCulture) : -1.0;
                    if (Math.Abs(avgVal - 8.55) > 0.001)
                        errors.Add("ReviewScoreService lookup average expected 8.55, got " + avgVal.ToString(CultureInfo.InvariantCulture));
                    if (!sawJikanUrl.Contains("/v4/manga/2"))
                        errors.Add("ReviewScoreService should reuse AniList idMal=2 for Jikan lookup, saw: " + sawJikanUrl);
                    Dictionary<string, object> sSites = sData.ContainsKey("sites") ? sData["sites"] as Dictionary<string, object> : null;
                    if (sSites == null || !sSites.ContainsKey("anilist") || !sSites.ContainsKey("mal") || !sSites.ContainsKey("mangaupdates"))
                        errors.Add("ReviewScoreService lookup missing one or more site entries");
                    if (sData.ContainsKey("review") && sData["review"] != null)
                        errors.Add("ReviewScoreService review should be null when includeReview=false");
                    if (!sData.ContainsKey("reviewFetched") || !(sData["reviewFetched"] is bool) || (bool)sData["reviewFetched"])
                        errors.Add("ReviewScoreService reviewFetched should be false when includeReview=false");
                    if (!sData.ContainsKey("partial") || !(sData["partial"] is bool) || (bool)sData["partial"])
                        errors.Add("ReviewScoreService partial should be false when all hosts succeed");
                }

                // Cache hit without review should NOT hit transport again
                int callsBeforeCacheHit = scoreCalls;
                Dictionary<string, object> sCached = mockScores.Lookup("Berserk", null, 0, 0, 0, false);
                if (scoreCalls != callsBeforeCacheHit || !(sCached["ok"] is bool) || !(bool)sCached["ok"])
                    errors.Add("ReviewScoreService should return cached entry without extra HTTP calls");

                // Upgrading to includeReview=true MUST re-fetch and return sanitized review
                Dictionary<string, object> sWithReview = mockScores.Lookup("Berserk", null, 0, 0, 0, true);
                if (scoreCalls <= callsBeforeCacheHit)
                    errors.Add("ReviewScoreService includeReview=true should refresh cache lacking review");
                Dictionary<string, object> srData = sWithReview.ContainsKey("data") ? sWithReview["data"] as Dictionary<string, object> : null;
                Dictionary<string, object> revObj = srData != null && srData.ContainsKey("review") ? srData["review"] as Dictionary<string, object> : null;
                if (revObj == null || Convert.ToString(revObj["summary"]).IndexOf("secret", StringComparison.OrdinalIgnoreCase) >= 0)
                    errors.Add("ReviewScoreService review missing or spoiler not stripped");
                if (srData == null || !srData.ContainsKey("reviewFetched") || !(srData["reviewFetched"] is bool) || !(bool)srData["reviewFetched"])
                    errors.Add("ReviewScoreService reviewFetched should be true when includeReview=true");

                // Verify disk cache persistence with a fresh instance
                int diskTestCalls = 0;
                ReviewScoreService reloadedScores = new ReviewScoreService(
                    scoreCachePath,
                    delegate(string method, string url, string body) { Interlocked.Increment(ref diskTestCalls); return "{}"; },
                    true,
                    null);
                Dictionary<string, object> sFromDisk = reloadedScores.Lookup("Berserk", null, 0, 0, 0, true);
                if (diskTestCalls != 0 || !(sFromDisk["ok"] is bool) || !(bool)sFromDisk["ok"])
                    errors.Add("ReviewScoreService should load 7-day cache from disk");

                // forceRefresh=true MUST bypass cache even when reviewFetched=true
                int callsBeforeForce = scoreCalls;
                Dictionary<string, object> sForced = mockScores.Lookup("Berserk", null, 0, 0, 0, true, null, null, true);
                if (scoreCalls <= callsBeforeForce || !(sForced["ok"] is bool) || !(bool)sForced["ok"])
                    errors.Add("ReviewScoreService forceRefresh=true should bypass fresh cache");

                // (4) Partial failure (Jikan fails) still returns AniList + MU cleanly and caches partial entry
                ReviewScoreService.ResetCircuitBreakers();
                int partialCalls = 0;
                ReviewScoreService partialScores = new ReviewScoreService(
                    Path.Combine(scoreTempDir, "partial-cache.json"),
                    delegate(string method, string url, string body)
                    {
                        Interlocked.Increment(ref partialCalls);
                        if (url.Contains("graphql.anilist.co"))
                        {
                            return "{\"data\":{\"Media\":{\"id\":1,\"averageScore\":80,\"popularity\":500,\"siteUrl\":\"https://anilist.co/manga/1\"}}}";
                        }
                        if (url.Contains("api.jikan.moe"))
                        {
                            throw new WebException("Simulated HTTP 429 rate limit");
                        }
                        if (url.Contains("api.mangaupdates.com"))
                        {
                            return "{\"series_id\":10,\"bayesian_rating\":9.0,\"rating_votes\":100,\"url\":\"https://www.mangaupdates.com/series/10\"}";
                        }
                        return "{}";
                    },
                    true,
                    null);
                Dictionary<string, object> pRes = partialScores.Lookup("Test Work", null, 55, 1, 10, false);
                Dictionary<string, object> pData = pRes.ContainsKey("data") ? pRes["data"] as Dictionary<string, object> : null;
                Dictionary<string, object> pSites = pData != null ? pData["sites"] as Dictionary<string, object> : null;
                if (!(pRes["ok"] is bool) || !(bool)pRes["ok"] || pSites == null ||
                    !pSites.ContainsKey("anilist") || !pSites.ContainsKey("mangaupdates") || pSites.ContainsKey("mal"))
                {
                    errors.Add("ReviewScoreService should isolate Jikan failure and keep AniList/MU");
                }
                else
                {
                    double pAvg = Convert.ToDouble(pData["averageScore"], CultureInfo.InvariantCulture);
                    if (Math.Abs(pAvg - 8.5) > 0.001)
                        errors.Add("ReviewScoreService partial average expected 8.5, got " + pAvg.ToString(CultureInfo.InvariantCulture));
                    if (!pData.ContainsKey("partial") || !(pData["partial"] is bool) || !(bool)pData["partial"])
                        errors.Add("ReviewScoreService partial should be true when Jikan fails");
                }

                // (5) Unrelated title rejection & zero/unrated -> null averageScore (and cached!)
                ReviewScoreService.ResetCircuitBreakers();
                int rejectCalls = 0;
                ReviewScoreService rejectScores = new ReviewScoreService(
                    Path.Combine(scoreTempDir, "reject-cache.json"),
                    delegate(string method, string url, string body)
                    {
                        Interlocked.Increment(ref rejectCalls);
                        if (url.Contains("graphql.anilist.co"))
                        {
                            return "{\"data\":{\"Page\":{\"media\":[{\"id\":1,\"averageScore\":0,\"meanScore\":0,\"title\":{\"english\":\"Berserk of Gluttony\"}}]}}}";
                        }
                        if (url.Contains("api.jikan.moe"))
                        {
                            return "{\"data\":[{\"mal_id\":9,\"title\":\"Berserk of Gluttony\",\"score\":7.1,\"scored_by\":100}]}";
                        }
                        if (url.Contains("api.mangaupdates.com"))
                        {
                            return "{\"results\":[{\"record\":{\"series_id\":8,\"title\":\"Berserk\",\"bayesian_rating\":0,\"rating_votes\":0}}]}";
                        }
                        if (url.Contains("api.mangadex.org/manga?"))
                        {
                            return "{\"data\":[{\"id\":\"22222222-2222-4222-8222-222222222222\",\"attributes\":{\"title\":{\"en\":\"Berserk of Gluttony\"},\"altTitles\":[],\"links\":{}}}]}";
                        }
                        return "{}";
                    },
                    true,
                    null);
                Dictionary<string, object> rRes = rejectScores.Lookup("Berserk", null, 0, 0, 0, true);
                Dictionary<string, object> rData = rRes.ContainsKey("data") ? rRes["data"] as Dictionary<string, object> : null;
                Dictionary<string, object> rSites = rData != null ? rData["sites"] as Dictionary<string, object> : null;
                if (!(rRes["ok"] is bool) || !(bool)rRes["ok"] || rData == null ||
                    rData["averageScore"] != null || (rSites != null && rSites.Count != 0))
                {
                    errors.Add("ReviewScoreService should reject unrelated titles and return null averageScore for unrated works");
                }
                int rejectCallsAfterFirst = rejectCalls;
                rejectScores.Lookup("Berserk", null, 0, 0, 0, true);
                if (rejectCalls != rejectCallsAfterFirst)
                    errors.Add("ReviewScoreService should cache checked-unrated titles with reviewFetched=true");
                rejectScores.Lookup("Berserk", null, 0, 0, 0, true, null, null, true);
                if (rejectCalls <= rejectCallsAfterFirst)
                    errors.Add("ReviewScoreService forceRefresh=true should re-fetch unrated cached titles");

                // (6) MangaDex UUID extraction, base-36 MU link decoding, strict match, cross-site linking & 4-site average
                string sampleMdUuid = "32d76d19-8a05-4db0-9fc2-e0b0648fe9d0";
                if (ReviewScoreService.ExtractMangaDexUuid(sampleMdUuid.ToUpperInvariant(), null) != sampleMdUuid)
                    errors.Add("ExtractMangaDexUuid failed on raw uppercase UUID");
                if (ReviewScoreService.ExtractMangaDexUuid(null, "https://mangadex.org/title/" + sampleMdUuid + "/solo-leveling") != sampleMdUuid)
                    errors.Add("ExtractMangaDexUuid failed on /title/<uuid> URL");
                if (ReviewScoreService.ExtractMangaDexUuid(null, "https://mangadex.org/manga/" + sampleMdUuid + "?tab=art") != sampleMdUuid)
                    errors.Add("ExtractMangaDexUuid failed on /manga/<uuid> URL");
                if (ReviewScoreService.ExtractMangaDexUuid("not-a-uuid", "https://example.com/123") != null)
                    errors.Add("ExtractMangaDexUuid should return null for invalid input");

                long parsedMuDec;
                long parsedMuB36;
                long parsedMuBad;
                if (!ReviewScoreService.TryParseMangaUpdatesLinkId("123456", out parsedMuDec) || parsedMuDec != 123456L)
                    errors.Add("TryParseMangaUpdatesLinkId failed on decimal ID");
                if (!ReviewScoreService.TryParseMangaUpdatesLinkId("6852zo6", out parsedMuB36) || parsedMuB36 != 13552961046L)
                    errors.Add("TryParseMangaUpdatesLinkId failed on base-36 slug 6852zo6, got " + parsedMuB36);
                if (ReviewScoreService.TryParseMangaUpdatesLinkId("bad-slug!", out parsedMuBad))
                    errors.Add("TryParseMangaUpdatesLinkId should reject non-alphanumeric slug");

                ReviewScoreService.ResetCircuitBreakers();
                int mdAniCalls = 0;
                bool sawAniIdRetry = false;
                bool sawMdDiscoveredMal = false;
                bool sawMdDiscoveredMu = false;
                ReviewScoreService mdCrossScores = new ReviewScoreService(
                    Path.Combine(scoreTempDir, "md-cross-cache.json"),
                    delegate(string method, string url, string body)
                    {
                        if (url.Contains("api.mangadex.org/manga?"))
                        {
                            return "{\"data\":[" +
                                "{\"id\":\"99999999-9999-4999-8999-999999999999\",\"attributes\":{\"title\":{\"en\":\"Solo Leveling: Ragnarok\"},\"altTitles\":[],\"links\":{}}}," +
                                "{\"id\":\"" + sampleMdUuid + "\",\"attributes\":{\"title\":{\"en\":\"Solo Leveling\"},\"altTitles\":[{\"ja-ro\":\"Na Honjaman Level Up\"}],\"links\":{\"al\":\"105398\",\"mal\":\"121496\",\"mu\":\"6852zo6\"}}}" +
                                "]}";
                        }
                        if (url.Contains("api.mangadex.org/statistics/manga/" + sampleMdUuid))
                        {
                            return "{\"statistics\":{\"" + sampleMdUuid + "\":{\"rating\":{\"average\":8.75,\"bayesian\":8.81},\"follows\":4356}}}";
                        }
                        if (url.Contains("graphql.anilist.co"))
                        {
                            Interlocked.Increment(ref mdAniCalls);
                            if (body != null && body.Contains("105398"))
                            {
                                sawAniIdRetry = true;
                                return "{\"data\":{\"Media\":{\"id\":105398,\"idMal\":121496,\"averageScore\":85,\"meanScore\":84,\"popularity\":90000,\"siteUrl\":\"https://anilist.co/manga/105398\",\"title\":{\"english\":\"Solo Leveling\",\"romaji\":\"Na Honjaman Level Up\"},\"synonyms\":[]}}}";
                            }
                            return "{\"data\":{\"Page\":{\"media\":[]}}}";
                        }
                        if (url.Contains("api.jikan.moe/v4/manga/121496"))
                        {
                            sawMdDiscoveredMal = true;
                            return "{\"data\":{\"mal_id\":121496,\"score\":8.67,\"scored_by\":300000,\"url\":\"https://myanimelist.net/manga/121496\"}}";
                        }
                        if (url.Contains("api.mangaupdates.com/v1/series/13552961046"))
                        {
                            sawMdDiscoveredMu = true;
                            return "{\"series_id\":13552961046,\"title\":\"Solo Leveling\",\"bayesian_rating\":8.44,\"rating_votes\":5000,\"url\":\"https://www.mangaupdates.com/series/6852zo6\"}";
                        }
                        return "{}";
                    },
                    true,
                    null);
                Dictionary<string, object> mdRes = mdCrossScores.Lookup("Solo Leveling", null, 0, 0, 0, true);
                Dictionary<string, object> mdData = mdRes.ContainsKey("data") ? mdRes["data"] as Dictionary<string, object> : null;
                Dictionary<string, object> mdSites = mdData != null ? mdData["sites"] as Dictionary<string, object> : null;
                if (!(mdRes["ok"] is bool) || !(bool)mdRes["ok"] || mdSites == null || mdSites.Count != 4)
                {
                    errors.Add("ReviewScoreService MangaDex cross-linking expected 4 sites");
                }
                else
                {
                    Dictionary<string, object> mdSite = mdSites["mangadex"] as Dictionary<string, object>;
                    if (mdSite == null || !(mdSite["remoteId"] is string) || (string)mdSite["remoteId"] != sampleMdUuid)
                        errors.Add("ReviewScoreService mangadex.remoteId must remain a UUID string");
                    if (mdSite == null || Math.Abs(Convert.ToDouble(mdSite["score"], CultureInfo.InvariantCulture) - 8.81) > 0.001)
                        errors.Add("ReviewScoreService mangadex should prefer rating.bayesian=8.81");
                    double avg4 = Convert.ToDouble(mdData["averageScore"], CultureInfo.InvariantCulture);
                    double expectedAvg4 = ReviewScoreService.ComputeAverageScore(new double[] { 8.81, 8.5, 8.67, 8.44 }).Value;
                    if (Math.Abs(avg4 - expectedAvg4) > 0.001)
                        errors.Add("ReviewScoreService 4-site average mismatch: got " + avg4 + " expected " + expectedAvg4);
                    if (!sawAniIdRetry || !sawMdDiscoveredMal || !sawMdDiscoveredMu || mdAniCalls != 2)
                        errors.Add("ReviewScoreService MangaDex cross-linking did not trigger AniList retry/MAL/MU ID lookups");
                }

                // (7) Circuit breaker: 2 consecutive timeouts open Jikan circuit for 5m while caching partial success
                ReviewScoreService.ResetCircuitBreakers();
                DateTime fakeNow = new DateTime(2026, 12, 30, 12, 0, 0, DateTimeKind.Utc);
                int cbJikanCalls = 0;
                int cbMdCalls = 0;
                ReviewScoreService cbScores = new ReviewScoreService(
                    Path.Combine(scoreTempDir, "cb-cache.json"),
                    delegate(string method, string url, string body)
                    {
                        if (url.Contains("api.jikan.moe"))
                        {
                            int n = Interlocked.Increment(ref cbJikanCalls);
                            if (n <= 2) throw new WebException("Simulated timeout");
                            return "{\"data\":{\"mal_id\":77,\"score\":8.1,\"scored_by\":1000,\"url\":\"https://myanimelist.net/manga/77\"}}";
                        }
                        if (url.Contains("api.mangadex.org/manga/"))
                        {
                            Interlocked.Increment(ref cbMdCalls);
                            return "{\"data\":{\"id\":\"" + sampleMdUuid + "\",\"attributes\":{\"title\":{\"en\":\"Circuit Test\"},\"altTitles\":[],\"links\":{}}}}";
                        }
                        if (url.Contains("api.mangadex.org/statistics/manga/"))
                        {
                            return "{\"statistics\":{\"" + sampleMdUuid + "\":{\"rating\":{\"bayesian\":8.2},\"follows\":500}}}";
                        }
                        if (url.Contains("graphql.anilist.co"))
                        {
                            return "{\"data\":{\"Media\":{\"id\":501,\"averageScore\":80,\"popularity\":900,\"siteUrl\":\"https://anilist.co/manga/501\"}}}";
                        }
                        if (url.Contains("api.mangaupdates.com"))
                        {
                            return "{\"series_id\":601,\"bayesian_rating\":8.4,\"rating_votes\":200,\"url\":\"https://www.mangaupdates.com/series/601\"}";
                        }
                        return "{}";
                    },
                    true,
                    delegate { return fakeNow; });

                Dictionary<string, object> cb1 = cbScores.Lookup("CB One", null, 71, 501, 601, true, sampleMdUuid, null, false);
                Dictionary<string, object> cb2 = cbScores.Lookup("CB Two", null, 72, 501, 601, true, sampleMdUuid, null, false);
                int jikanAfterOpen = cbJikanCalls;
                Dictionary<string, object> cb3 = cbScores.Lookup("CB Three", null, 73, 501, 601, true, sampleMdUuid, null, false);
                Dictionary<string, object> cb3Data = cb3.ContainsKey("data") ? cb3["data"] as Dictionary<string, object> : null;
                if (jikanAfterOpen != 2 || cbJikanCalls != 2)
                    errors.Add("Circuit breaker should skip Jikan immediately on 3rd lookup after 2 timeouts, calls=" + cbJikanCalls);
                if (cb3Data == null || !(cb3Data["partial"] is bool) || !(bool)cb3Data["partial"])
                    errors.Add("Circuit breaker partial lookup should mark partial=true");
                Dictionary<string, object> cb3Sites = cb3Data != null ? cb3Data["sites"] as Dictionary<string, object> : null;
                if (cb3Sites == null || !cb3Sites.ContainsKey("mangadex") || !cb3Sites.ContainsKey("anilist") || cb3Sites.ContainsKey("mal"))
                    errors.Add("Circuit breaker should keep MangaDex+AniList when Jikan circuit is open");

                // Partial entry MUST be cached and served with 0 extra calls before 24h
                int mdCallsBeforeCbCache = cbMdCalls;
                cbScores.Lookup("CB Three", null, 73, 501, 601, true, sampleMdUuid, null, false);
                if (cbMdCalls != mdCallsBeforeCbCache)
                    errors.Add("Partial-success lookup should be cached for 24h");

                // After 25h, partial cache expires and circuit cooldown (5m) has elapsed so Jikan recovers
                fakeNow = fakeNow.AddHours(25);
                Dictionary<string, object> cb4 = cbScores.Lookup("CB Three", null, 73, 501, 601, true, sampleMdUuid, null, false);
                Dictionary<string, object> cb4Data = cb4.ContainsKey("data") ? cb4["data"] as Dictionary<string, object> : null;
                Dictionary<string, object> cb4Sites = cb4Data != null ? cb4Data["sites"] as Dictionary<string, object> : null;
                if (cbJikanCalls != 3 || cb4Data == null || (bool)cb4Data["partial"] || cb4Sites == null || !cb4Sites.ContainsKey("mal"))
                    errors.Add("Circuit breaker should recover after cooldown and refresh expired 24h partial cache");
                if (!(cb1["ok"] is bool) || !(bool)cb1["ok"] || !(cb2["ok"] is bool) || !(bool)cb2["ok"])
                    errors.Add("Circuit breaker initial partial lookups should still return ok=true");
                ReviewScoreService.ResetCircuitBreakers();

                // (8) IsScoreTitleMatch: subtitle prefixes, honorifics, romaji wo/o, and false-positive rejections
                if (!ReviewScoreService.IsScoreTitleMatch(
                    "An Introvert's Hookup Hiccups",
                    "An Introvert's Hookup Hiccups: This Gyaru Is Head Over Heels for Me!"))
                {
                    errors.Add("IsScoreTitleMatch should accept subtitle prefix (An Introvert's Hookup Hiccups)");
                }
                if (!ReviewScoreService.IsScoreTitleMatch(
                    "Did You Think You Could Live Normally Even in a World With a 1:5 Male-To-Female Ratio?!",
                    "Did You Think You Could Live Normally Even in a World With a 1:5 Male-to-Female Ratio?: When Deeply Intense Feelings..."))
                {
                    errors.Add("IsScoreTitleMatch should accept subtitle prefix with internal ratio 1:5");
                }
                if (!ReviewScoreService.IsScoreTitleMatch(
                    "Tell Me You Like Me More Than Nanami-san",
                    "Tell Me You Like Me More Than Nanami-chan"))
                {
                    errors.Add("IsScoreTitleMatch should accept -san vs -chan honorific variant");
                }
                if (!ReviewScoreService.IsScoreTitleMatch(
                    "Kimi to Sakura no Hanataba o",
                    "Kimi to Sakura no Hanataba wo"))
                {
                    errors.Add("IsScoreTitleMatch should accept romaji o vs wo particle variant");
                }
                if (ReviewScoreService.IsScoreTitleMatch("Berserk", "Berserk of Gluttony"))
                    errors.Add("IsScoreTitleMatch should reject Berserk vs Berserk of Gluttony");
                if (ReviewScoreService.IsScoreTitleMatch("Berserk", "Berserk: The Golden Age"))
                    errors.Add("IsScoreTitleMatch should reject Berserk vs Berserk: The Golden Age");
                if (ReviewScoreService.IsScoreTitleMatch("Solo Leveling", "Solo Leveling: Ragnarok"))
                    errors.Add("IsScoreTitleMatch should reject Solo Leveling vs Solo Leveling: Ragnarok");

                // (9) MU detail associated lookup + Phase C MU -> MangaDex -> AniList cross-bridge
                ReviewScoreService.ResetCircuitBreakers();
                string phaseCMdUuid = "44444444-4444-4444-8444-444444444444";
                bool sawMuDetail = false;
                bool sawPhaseCMdSearch = false;
                bool sawPhaseCAniById = false;
                ReviewScoreService phaseCScores = new ReviewScoreService(
                    Path.Combine(scoreTempDir, "phasec-cache.json"),
                    delegate(string method, string url, string body)
                    {
                        if (url.Contains("api.mangadex.org/manga?"))
                        {
                            if (url.Contains("Kimi%20to%20Sakura%20no%20Hanataba%20o"))
                            {
                                sawPhaseCMdSearch = true;
                                return "{\"data\":[{\"id\":\"" + phaseCMdUuid + "\",\"attributes\":{\"title\":{\"ja-ro\":\"Kimi to Sakura no Hanataba wo\"},\"altTitles\":[],\"links\":{\"al\":\"777001\"}}}]}";
                            }
                            return "{\"data\":[]}";
                        }
                        if (url.Contains("api.mangadex.org/statistics/manga/" + phaseCMdUuid))
                        {
                            return "{\"statistics\":{\"" + phaseCMdUuid + "\":{\"rating\":{\"bayesian\":8.45},\"follows\":1200}}}";
                        }
                        if (url.Contains("graphql.anilist.co"))
                        {
                            if (body != null && body.Contains("777001"))
                            {
                                sawPhaseCAniById = true;
                                return "{\"data\":{\"Media\":{\"id\":777001,\"averageScore\":81,\"popularity\":3500,\"siteUrl\":\"https://anilist.co/manga/777001\",\"title\":{\"romaji\":\"Kimi to Sakura no Hanataba wo\"},\"synonyms\":[]}}}";
                            }
                            return "{\"data\":{\"Page\":{\"media\":[]}}}";
                        }
                        if (url.Contains("api.jikan.moe"))
                        {
                            return "{\"data\":[]}";
                        }
                        if (url.Contains("api.mangaupdates.com/v1/series/search"))
                        {
                            return "{\"results\":[{\"record\":{\"series_id\":555001,\"title\":\"Kimi to Sakura no Hanataba o\",\"bayesian_rating\":8.12,\"rating_votes\":140}}]}";
                        }
                        if (url.Contains("api.mangaupdates.com/v1/series/555001"))
                        {
                            sawMuDetail = true;
                            return "{\"series_id\":555001,\"title\":\"Kimi to Sakura no Hanataba o\",\"bayesian_rating\":8.12,\"rating_votes\":140,\"url\":\"https://www.mangaupdates.com/series/555001\",\"associated\":[{\"title\":\"A Bouquet of Cherry Blossoms for You\"}]}";
                        }
                        return "{}";
                    },
                    true,
                    null);

                Dictionary<string, object> pcRes = phaseCScores.Lookup("A Bouquet of Cherry Blossoms for You", null, 0, 0, 0, false);
                Dictionary<string, object> pcData = pcRes.ContainsKey("data") ? pcRes["data"] as Dictionary<string, object> : null;
                Dictionary<string, object> pcSites = pcData != null ? pcData["sites"] as Dictionary<string, object> : null;
                if (!(pcRes["ok"] is bool) || !(bool)pcRes["ok"] || !sawMuDetail || !sawPhaseCMdSearch || !sawPhaseCAniById ||
                    pcSites == null || !pcSites.ContainsKey("mangaupdates") || !pcSites.ContainsKey("mangadex") || !pcSites.ContainsKey("anilist"))
                {
                    errors.Add("Phase C MU->MangaDex->AniList cross-bridge failed: muDetail=" + sawMuDetail +
                        " mdSearch=" + sawPhaseCMdSearch + " aniById=" + sawPhaseCAniById);
                }
                else
                {
                    double pcAvg = Convert.ToDouble(pcData["averageScore"], CultureInfo.InvariantCulture);
                    double pcExpected = ReviewScoreService.ComputeAverageScore(new double[] { 8.12, 8.45, 8.1 }).Value;
                    if (Math.Abs(pcAvg - pcExpected) > 0.001)
                        errors.Add("Phase C average mismatch: got " + pcAvg + " expected " + pcExpected);
                }

                // (10) SchemaVersion = 2 invalidates cached version 1 unrated entries
                ReviewScoreService.ResetCircuitBreakers();
                string v1CachePath = Path.Combine(scoreTempDir, "v1-cache.json");
                long freshNowMs = (long)Math.Round((DateTime.UtcNow - new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)).TotalMilliseconds);
                string staleKey = "al:0|mal:0|mu:0|md:|t:stale v1 title";
                string v1CacheJson = "{\"version\":2,\"entries\":{\"" + staleKey + "\":{\"updatedAtMs\":" +
                    freshNowMs.ToString(CultureInfo.InvariantCulture) +
                    ",\"hasReviewFetched\":true,\"partial\":false,\"data\":{\"version\":1,\"updatedAt\":" +
                    freshNowMs.ToString(CultureInfo.InvariantCulture) +
                    ",\"reviewFetched\":true,\"partial\":false,\"averageScore\":null,\"sites\":{},\"review\":null}}}}";
                File.WriteAllText(v1CachePath, v1CacheJson, new UTF8Encoding(false));

                int v2RefetchCalls = 0;
                ReviewScoreService v2Scores = new ReviewScoreService(
                    v1CachePath,
                    delegate(string method, string url, string body)
                    {
                        Interlocked.Increment(ref v2RefetchCalls);
                        if (url.Contains("api.mangaupdates.com/v1/series/search"))
                        {
                            return "{\"results\":[{\"record\":{\"series_id\":666001,\"title\":\"Stale V1 Title\",\"bayesian_rating\":7.9,\"rating_votes\":80}}]}";
                        }
                        if (url.Contains("api.mangadex.org/manga?")) return "{\"data\":[]}";
                        if (url.Contains("graphql.anilist.co")) return "{\"data\":{\"Page\":{\"media\":[]}}}";
                        if (url.Contains("api.jikan.moe")) return "{\"data\":[]}";
                        return "{}";
                    },
                    true,
                    null);
                Dictionary<string, object> v2Res = v2Scores.Lookup("Stale V1 Title", null, 0, 0, 0, true);
                Dictionary<string, object> v2Data = v2Res.ContainsKey("data") ? v2Res["data"] as Dictionary<string, object> : null;
                if (v2RefetchCalls == 0 || v2Data == null ||
                    Convert.ToInt32(v2Data["version"], CultureInfo.InvariantCulture) != ReviewScoreService.SchemaVersion ||
                    v2Data["averageScore"] == null)
                {
                    errors.Add("SchemaVersion=2 should ignore and re-fetch cached version=1 unrated entry");
                }
                int callsAfterV2 = v2RefetchCalls;
                v2Scores.Lookup("Stale V1 Title", null, 0, 0, 0, true);
                if (v2RefetchCalls != callsAfterV2)
                    errors.Add("SchemaVersion=2 entry should be cached after re-fetch");
                ReviewScoreService.ResetCircuitBreakers();
            }
            catch (Exception ex)
            {
                ReviewScoreService.ResetCircuitBreakers();
                errors.Add("ReviewScoreService self-test threw: " + ex.Message);
            }
            finally
            {
                try { if (Directory.Exists(scoreTempDir)) Directory.Delete(scoreTempDir, true); } catch { }
            }

            // SupabaseLiveService offline normalization, realtime parsing, and unconfigured fallback checks
            try
            {
                string nk1 = SupabaseLiveService.NormalizeScoreCacheTitleKey("  Solo   Leveling: (ARISE)!  ");
                if (nk1 != "solo leveling arise")
                    errors.Add("SupabaseLiveService.NormalizeScoreCacheTitleKey failed for punctuation: got '" + nk1 + "'");

                string nk2 = SupabaseLiveService.NormalizeScoreCacheTitleKey("\uFF22\uFF45\uFF52\uFF53\uFF45\uFF52\uFF4B");
                if (nk2 != "berserk")
                    errors.Add("SupabaseLiveService.NormalizeScoreCacheTitleKey failed NFKC: got '" + nk2 + "'");

                string nkEmpty = SupabaseLiveService.NormalizeScoreCacheTitleKey("!!!   ---");
                if (nkEmpty != "")
                    errors.Add("SupabaseLiveService.NormalizeScoreCacheTitleKey expected empty for punctuation-only input");

                string longTitle = new string('a', 210);
                string nkLong = SupabaseLiveService.NormalizeScoreCacheTitleKey(longTitle);
                if (nkLong.Length != 160)
                    errors.Add("SupabaseLiveService.NormalizeScoreCacheTitleKey expected max length 160, got " + nkLong.Length);

                string hbFrame = "{\"topic\":\"phoenix\",\"event\":\"phx_reply\",\"payload\":{\"status\":\"ok\",\"response\":{}},\"ref\":\"1\"}";
                if (SupabaseLiveService.ParseRealtimePulseRecord(hbFrame) != null)
                    errors.Add("SupabaseLiveService.ParseRealtimePulseRecord should ignore phx_reply/heartbeat");

                string sysFrame = "{\"topic\":\"realtime:public:meowmi_sync_pulses\",\"event\":\"system\",\"payload\":{\"status\":\"ok\"}}";
                if (SupabaseLiveService.ParseRealtimePulseRecord(sysFrame) != null)
                    errors.Add("SupabaseLiveService.ParseRealtimePulseRecord should ignore system frames");

                if (SupabaseLiveService.ParseRealtimePulseRecord("{not valid json") != null)
                    errors.Add("SupabaseLiveService.ParseRealtimePulseRecord should return null for malformed JSON");

                string pulseFrame = "{\"topic\":\"realtime:public:meowmi_sync_pulses\",\"event\":\"postgres_changes\",\"payload\":{\"data\":{\"type\":\"UPDATE\",\"record\":{\"device_id\":\"android-123\",\"platform\":\"android\",\"event_kind\":\"drive_synced\",\"drive_synced_at\":1700000000000}}}}";
                Dictionary<string, object> parsedPulse = SupabaseLiveService.ParseRealtimePulseRecord(pulseFrame);
                if (parsedPulse == null || Convert.ToString(parsedPulse["device_id"]) != "android-123" ||
                    Convert.ToString(parsedPulse["event_kind"]) != "drive_synced")
                {
                    errors.Add("SupabaseLiveService.ParseRealtimePulseRecord failed to parse valid UPDATE frame");
                }

                string deleteFrame = "{\"topic\":\"realtime:public:meowmi_sync_pulses\",\"event\":\"postgres_changes\",\"payload\":{\"data\":{\"type\":\"DELETE\",\"record\":{\"device_id\":\"android-123\",\"event_kind\":\"drive_synced\"}}}}";
                if (SupabaseLiveService.ParseRealtimePulseRecord(deleteFrame) != null)
                    errors.Add("SupabaseLiveService.ParseRealtimePulseRecord should ignore DELETE frames");

                if (!SupabaseLiveService.IsRealtimeJoinOkReply("{\"event\":\"phx_reply\",\"ref\":\"1\",\"payload\":{\"status\":\"ok\",\"response\":{}}}", "1"))
                    errors.Add("SupabaseLiveService.IsRealtimeJoinOkReply should accept ok join reply");
                if (SupabaseLiveService.IsRealtimeJoinOkReply("{\"event\":\"phx_reply\",\"ref\":\"1\",\"payload\":{\"status\":\"error\"}}", "1"))
                    errors.Add("SupabaseLiveService.IsRealtimeJoinOkReply should reject error join reply");
                if (SupabaseLiveService.IsRealtimeJoinOkReply("{\"event\":\"phx_reply\",\"ref\":\"2\",\"payload\":{\"status\":\"ok\"}}", "1"))
                    errors.Add("SupabaseLiveService.IsRealtimeJoinOkReply should reject non-join ref");

                string inFilter = SupabaseLiveService.BuildInQueryFilter(new string[] { "solo leveling", "berserk" }, 0, 2);
                if (inFilter != "%22solo%20leveling%22,%22berserk%22")
                    errors.Add("SupabaseLiveService.BuildInQueryFilter mismatch: " + inFilter);

                string wsUrl = SupabaseLiveService.BuildRealtimeWebSocketUrl("https://example.supabase.co/", "pub-key-1");
                if (wsUrl != "wss://example.supabase.co/realtime/v1/websocket?apikey=pub-key-1&vsn=1.0.0")
                    errors.Add("SupabaseLiveService.BuildRealtimeWebSocketUrl mismatch: " + wsUrl);

                string sbTempDir = Path.Combine(BridgeHelper.GetTempDir(), "tachimeowmi-selftest-sb-" + Guid.NewGuid().ToString("N"));
                try
                {
                    Directory.CreateDirectory(sbTempDir);
                    using (SupabaseLiveService unconfigured = new SupabaseLiveService(
                        "",
                        "",
                        Path.Combine(sbTempDir, "sb_session.json"),
                        Path.Combine(sbTempDir, "sb_device.txt"),
                        null))
                    {
                        if (unconfigured.IsConfigured)
                            errors.Add("SupabaseLiveService should report IsConfigured=false when url/key empty");
                        Dictionary<string, object> batchEmpty = unconfigured.FetchCachedScoresBatch(new string[] { "Berserk" });
                        if (batchEmpty == null || batchEmpty.Count != 0)
                            errors.Add("SupabaseLiveService unconfigured batch lookup should return empty dictionary");
                        if (unconfigured.PublishReadingPositionPulse(new Dictionary<string, object>()))
                            errors.Add("SupabaseLiveService unconfigured pulse should return false");
                        Dictionary<string, object> sbStatus = unconfigured.GetStatusSnapshot();
                        if (sbStatus == null || (bool)sbStatus["configured"] || (bool)sbStatus["liveConnected"])
                            errors.Add("SupabaseLiveService unconfigured status snapshot invalid");
                    }
                }
                finally
                {
                    try { if (Directory.Exists(sbTempDir)) Directory.Delete(sbTempDir, true); } catch { }
                }
            }
            catch (Exception ex)
            {
                errors.Add("SupabaseLiveService self-test threw: " + ex.Message);
            }

            // SYNC-001 Phase 1A/1B/1C offline self-tests
            string syncTempDir = Path.Combine(BridgeHelper.GetTempDir(), "tachimeowmi-selftest-sync-" + Guid.NewGuid().ToString("N"));
            try
            {
                Directory.CreateDirectory(syncTempDir);

                // 1A: cloudDeletePolicyVersion=2 migration resets legacy deleteDriveBackupOnLocalDelete=true to false
                string legacyCfgPath = Path.Combine(syncTempDir, "config.json");
                File.WriteAllText(
                    legacyCfgPath,
                    "{\"googleClientId\":\"\",\"deleteDriveBackupOnLocalDelete\":true,\"cloudDeletePolicyVersion\":1}",
                    new UTF8Encoding(false));
                Dictionary<string, object> migratedCfg = BridgeHelper.LoadConfig(legacyCfgPath, true);
                if (BridgeHelper.GetConfigBool(migratedCfg, "deleteDriveBackupOnLocalDelete", true))
                    errors.Add("cloudDeletePolicyVersion migration failed to reset deleteDriveBackupOnLocalDelete to false");
                if (BridgeHelper.GetConfigInt(migratedCfg, "cloudDeletePolicyVersion", 0, 0, 100) != 2)
                    errors.Add("cloudDeletePolicyVersion migration did not persist version 2");
                string persistedCfgRaw = File.ReadAllText(legacyCfgPath, Encoding.UTF8);
                JavaScriptSerializer checkJs = new JavaScriptSerializer();
                Dictionary<string, object> reloadedCfg = checkJs.Deserialize<Dictionary<string, object>>(persistedCfgRaw);
                if (reloadedCfg == null ||
                    BridgeHelper.GetConfigBool(reloadedCfg, "deleteDriveBackupOnLocalDelete", true) ||
                    BridgeHelper.GetConfigInt(reloadedCfg, "cloudDeletePolicyVersion", 0, 0, 100) != 2)
                {
                    errors.Add("cloudDeletePolicyVersion migration was not persisted to disk");
                }
                if (BridgeHelper.GetConfigBool(reloadedCfg, "windowsVaultEnabled", true))
                    errors.Add("windowsVaultEnabled should default to false");

                // 1A: Trash metadata validation helper
                string trashErr;
                Dictionary<string, object> validCaps = new Dictionary<string, object>();
                validCaps["canTrash"] = true;
                Dictionary<string, object> validProps = new Dictionary<string, object>();
                validProps["tachimeowmiRole"] = "chapter_cbz";
                validProps["tachimeowmiChapterHash"] = "0123456789abcdef0123456789abcdef";
                validProps["tachimeowmiMangaKey"] = "123|/manga/test";
                Dictionary<string, object> validMeta = new Dictionary<string, object>();
                validMeta["id"] = "abc12345678";
                validMeta["trashed"] = false;
                validMeta["capabilities"] = validCaps;
                validMeta["appProperties"] = validProps;
                if (!DriveLibraryService.ValidateTrashTargetMetadata(validMeta, "0123456789abcdef0123456789abcdef", "123|/manga/test", out trashErr))
                    errors.Add("ValidateTrashTargetMetadata rejected valid target: " + trashErr);
                validMeta["trashed"] = true;
                if (DriveLibraryService.ValidateTrashTargetMetadata(validMeta, "0123456789abcdef0123456789abcdef", "123|/manga/test", out trashErr))
                    errors.Add("ValidateTrashTargetMetadata should reject already trashed file");
                validMeta["trashed"] = false;
                validCaps["canTrash"] = false;
                if (DriveLibraryService.ValidateTrashTargetMetadata(validMeta, "0123456789abcdef0123456789abcdef", "123|/manga/test", out trashErr))
                    errors.Add("ValidateTrashTargetMetadata should reject canTrash=false");
                validCaps["canTrash"] = true;
                validProps["tachimeowmiRole"] = "other_file";
                if (DriveLibraryService.ValidateTrashTargetMetadata(validMeta, "0123456789abcdef0123456789abcdef", "123|/manga/test", out trashErr))
                    errors.Add("ValidateTrashTargetMetadata should reject wrong role");
                validProps["tachimeowmiRole"] = "chapter_cbz";
                if (DriveLibraryService.ValidateTrashTargetMetadata(validMeta, "ffffffffffffffffffffffffffffffff", "123|/manga/test", out trashErr))
                    errors.Add("ValidateTrashTargetMetadata should reject mismatched chapterHash");
                if (DriveLibraryService.ValidateTrashTargetMetadata(validMeta, "0123456789abcdef0123456789abcdef", "999|/manga/other", out trashErr))
                    errors.Add("ValidateTrashTargetMetadata should reject mismatched mangaKey");

                // 1B: confirm-removal token validation
                if (!SyncService.IsValidConfirmRemovalToken("rev_token-1234"))
                    errors.Add("IsValidConfirmRemovalToken rejected valid token");
                if (SyncService.IsValidConfirmRemovalToken("bad token\" --flag"))
                    errors.Add("IsValidConfirmRemovalToken should reject unsafe token");

                // 1C: VaultService PBKDF2 setup, unlock, lock, disable & backup exclusion
                string vaultPath = Path.Combine(syncTempDir, "vault_state.json");
                string hiddenPath = Path.Combine(syncTempDir, "vault_hidden_categories.json");
                File.WriteAllText(
                    hiddenPath,
                    "{\"hiddenCategoryNames\":[\"Secret Vault\"],\"hiddenMangaKeys\":[\"42|/manga/hidden\"]}",
                    new UTF8Encoding(false));

                VaultService vault = new VaultService(vaultPath, syncTempDir, legacyCfgPath);

                // Backup exclusion while disabled
                if (!vault.ShouldSkipMangaForBackup("42|/manga/hidden", new string[] { "Reading" }))
                    errors.Add("Vault disabled should skip hiddenMangaKeys");
                if (!vault.ShouldSkipMangaForBackup("99|/manga/mixed", new string[] { "Reading", "secret vault" }))
                    errors.Add("Vault disabled should skip hiddenCategoryNames (case-insensitive)");
                if (vault.ShouldSkipMangaForBackup("99|/manga/public", new string[] { "Reading" }))
                    errors.Add("Vault disabled should allow non-Vault manga");

                int vh;
                string vc;
                string ve;
                // Reject missing caveat
                vault.Setup("1234", false, out vh, out vc, out ve);
                if (vh != 400)
                    errors.Add("VaultService.Setup should reject missing acceptedLocalDbCaveat");
                // Reject short PIN
                vault.Setup("123", true, out vh, out vc, out ve);
                if (vh != 400)
                    errors.Add("VaultService.Setup should reject short PIN");
                // Reject over-long PIN
                vault.Setup("12345678901234567", true, out vh, out vc, out ve);
                if (vh != 400)
                    errors.Add("VaultService.Setup should reject PIN > 16 chars");

                // Valid setup
                Dictionary<string, object> setupStatus = vault.Setup("987654", true, out vh, out vc, out ve);
                if (vh != 200 || setupStatus == null || !(bool)setupStatus["enabled"] || !(bool)setupStatus["isUnlocked"])
                    errors.Add("VaultService.Setup valid call failed");

                string vaultRaw = File.ReadAllText(vaultPath, Encoding.UTF8);
                if (vaultRaw.IndexOf("987654", StringComparison.Ordinal) >= 0)
                    errors.Add("VaultService must never store plaintext PIN on disk");

                Dictionary<string, object> cfgAfterSetup = BridgeHelper.LoadConfig(legacyCfgPath, false);
                if (!BridgeHelper.GetConfigBool(cfgAfterSetup, "windowsVaultEnabled", false))
                    errors.Add("VaultService.Setup did not enable windowsVaultEnabled in config.json");

                // When enabled & unlocked, hidden items are allowed
                if (vault.ShouldSkipMangaForBackup("42|/manga/hidden", new string[] { "Secret Vault" }))
                    errors.Add("Unlocked Vault should allow backup of hidden manga");

                // Fresh instance MUST start locked on app start
                VaultService restartedVault = new VaultService(vaultPath, syncTempDir, legacyCfgPath);
                Dictionary<string, object> restartedStatus = restartedVault.GetStatus();
                if (!(bool)restartedStatus["enabled"] || (bool)restartedStatus["isUnlocked"])
                    errors.Add("VaultService must always start locked on fresh instance");
                if (!restartedVault.ShouldSkipMangaForBackup("42|/manga/hidden", new string[] { "Reading" }))
                    errors.Add("Locked Vault should skip hiddenMangaKeys");
                if (!restartedVault.ShouldSkipMangaForBackup("77|/manga/catonly", new string[] { "Secret Vault" }))
                    errors.Add("Locked Vault should skip hiddenCategoryNames");

                // Lock
                Dictionary<string, object> lockedStatus = vault.Lock();
                if ((bool)lockedStatus["isUnlocked"])
                    errors.Add("VaultService.Lock did not lock vault");

                // Unlock wrong PIN -> 403 INVALID_PIN
                vault.Unlock("000000", out vh, out vc, out ve);
                if (vh != 403 || !string.Equals(vc, "INVALID_PIN", StringComparison.Ordinal))
                    errors.Add("VaultService.Unlock wrong PIN should return 403 INVALID_PIN");

                // Unlock correct PIN -> 200
                Dictionary<string, object> unlockedStatus = vault.Unlock("987654", out vh, out vc, out ve);
                if (vh != 200 || unlockedStatus == null || !(bool)unlockedStatus["isUnlocked"])
                    errors.Add("VaultService.Unlock correct PIN failed");

                // Disable wrong PIN -> 403
                vault.Disable("111111", out vh, out vc, out ve);
                if (vh != 403 || !string.Equals(vc, "INVALID_PIN", StringComparison.Ordinal))
                    errors.Add("VaultService.Disable wrong PIN should return 403 INVALID_PIN");

                // Disable correct PIN -> 200, windowsVaultEnabled=false, hidden file intact
                Dictionary<string, object> disabledStatus = vault.Disable("987654", out vh, out vc, out ve);
                if (vh != 200 || disabledStatus == null || (bool)disabledStatus["enabled"] || (bool)disabledStatus["isUnlocked"])
                    errors.Add("VaultService.Disable correct PIN failed");
                Dictionary<string, object> cfgAfterDisable = BridgeHelper.LoadConfig(legacyCfgPath, false);
                if (BridgeHelper.GetConfigBool(cfgAfterDisable, "windowsVaultEnabled", true))
                    errors.Add("VaultService.Disable did not set windowsVaultEnabled=false in config.json");
                if (!File.Exists(hiddenPath))
                    errors.Add("VaultService.Disable must not purge Vault metadata files");
            }
            catch (Exception ex)
            {
                errors.Add("SYNC-001 Phase 1A-1C self-test threw: " + ex.Message);
            }
            finally
            {
                try
                {
                    if (Directory.Exists(syncTempDir))
                        Directory.Delete(syncTempDir, true);
                }
                catch { }
            }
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

        public static string GetRootDataDir()
        {
            string local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            return Path.Combine(local, "TachiMeowmi");
        }

        public static string GetBrowserProfileDir()
        {
            return Path.Combine(GetRootDataDir(), "browser-profile");
        }

        public static string GetSynopsesPath()
        {
            return Path.Combine(GetRootDataDir(), "synopses.json");
        }

        public static string GetPanelBookmarksPath()
        {
            return Path.Combine(GetRootDataDir(), "panel_bookmarks.json");
        }

        public static string GetAppDir()
        {
            return Path.Combine(GetRootDataDir(), "app");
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

        public static string GetPendingRemovalReviewPath()
        {
            return Path.Combine(GetSyncStateDir(), "pending_removal_review.json");
        }

        public static string GetReviewScoresCachePath()
        {
            return Path.Combine(GetSyncStateDir(), "review-scores-cache.json");
        }

        public static string GetSupabaseSessionPath()
        {
            return Path.Combine(GetSyncStateDir(), "supabase_session.json");
        }

        public static string GetSupabaseDeviceIdPath()
        {
            return Path.Combine(GetSyncStateDir(), "supabase_device_id.txt");
        }

        public static string GetVaultStatePath()
        {
            string local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            return Path.Combine(local, "TachiMeowmi", "vault_state.json");
        }

        public static string GetVaultHiddenCategoriesPath(string syncStateDir)
        {
            string dir = string.IsNullOrEmpty(syncStateDir) ? GetSyncStateDir() : syncStateDir;
            return Path.Combine(dir, "vault_hidden_categories.json");
        }

        public static Dictionary<string, object> LoadPendingRemovalReview()
        {
            string path = GetPendingRemovalReviewPath();
            if (!File.Exists(path)) return null;
            try
            {
                string raw = File.ReadAllText(path, Encoding.UTF8);
                if (string.IsNullOrWhiteSpace(raw)) return null;
                JavaScriptSerializer js = new JavaScriptSerializer();
                js.MaxJsonLength = 8 * 1024 * 1024;
                return js.Deserialize<Dictionary<string, object>>(raw);
            }
            catch
            {
                return null;
            }
        }

        public static bool DeletePendingRemovalReview()
        {
            string path = GetPendingRemovalReviewPath();
            if (!File.Exists(path)) return false;
            try
            {
                File.Delete(path);
                return true;
            }
            catch
            {
                return false;
            }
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
                GetLastSyncSummaryPath(),
                GetSupabaseSessionPath()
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

        // A manga engine keeps serving the web UI files it loaded when it started. One left
        // running by an earlier session would hide a newly installed web UI.
        public static bool IsEngineOlderThanWebUi(DateTime engineStartUtc, DateTime webUiStampUtc)
        {
            return engineStartUtc < webUiStampUtc;
        }

        public static int StopStaleEngines(string suwayomiDir)
        {
            int stopped = 0;
            try
            {
                string stampPath = Path.Combine(GetWebUiDir(suwayomiDir), WebUiStampFileName);
                if (!File.Exists(stampPath)) return 0;
                DateTime stampUtc = File.GetLastWriteTimeUtc(stampPath);
                string javaExe = Path.GetFullPath(Path.Combine(suwayomiDir, "jre", "bin", "java.exe"));
                foreach (Process p in Process.GetProcessesByName("java"))
                {
                    try
                    {
                        if (string.Equals(Path.GetFullPath(p.MainModule.FileName), javaExe,
                                StringComparison.OrdinalIgnoreCase) &&
                            IsEngineOlderThanWebUi(p.StartTime.ToUniversalTime(), stampUtc))
                        {
                            p.Kill();
                            p.WaitForExit(5000);
                            stopped++;
                        }
                    }
                    catch { }
                    finally { p.Dispose(); }
                }
            }
            catch { }
            return stopped;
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
            return LoadConfig(GetConfigPath(), true);
        }

        public static Dictionary<string, object> LoadConfig(string configPath, bool persistMigration)
        {
            Dictionary<string, object> cfg = new Dictionary<string, object>();
            cfg["googleClientId"] = "";
            cfg["googleClientSecret"] = "";
            cfg["suwayomiUrl"] = Program.SuwayomiUrl;
            cfg["suwayomiAuthMode"] = "NONE";
            cfg["suwayomiUsername"] = "";
            cfg["suwayomiPassword"] = "";
            cfg["syncIntervalMinutes"] = 5;
            cfg["syncIntervalDefaultMigrated"] = true;
            cfg["backupDownloadedChapters"] = false;
            cfg["deleteDriveBackupOnLocalDelete"] = false;
            cfg["cloudDeletePolicyVersion"] = 2;
            cfg["windowsVaultEnabled"] = false;
            cfg["autoSynopsisEnabled"] = true;

            if (string.IsNullOrEmpty(configPath) || !File.Exists(configPath))
            {
                return cfg;
            }
            try
            {
                string raw = File.ReadAllText(configPath, Encoding.UTF8);
                JavaScriptSerializer js = new JavaScriptSerializer();
                Dictionary<string, object> loaded = js.Deserialize<Dictionary<string, object>>(raw);
                if (loaded != null)
                {
                    foreach (KeyValuePair<string, object> kv in loaded)
                    {
                        cfg[kv.Key] = kv.Value;
                    }
                    bool hadVersion = loaded.ContainsKey("cloudDeletePolicyVersion") && loaded["cloudDeletePolicyVersion"] != null;
                    int policyVer = hadVersion ? GetConfigInt(loaded, "cloudDeletePolicyVersion", 0, 0, int.MaxValue) : 0;
                    bool intervalMigrated = GetConfigBool(loaded, "syncIntervalDefaultMigrated", false);
                    bool configChanged = false;
                    if (policyVer < 2)
                    {
                        cfg["deleteDriveBackupOnLocalDelete"] = false;
                        cfg["cloudDeletePolicyVersion"] = 2;
                        configChanged = true;
                    }
                    if (!intervalMigrated)
                    {
                        int currentInterval = GetConfigInt(loaded, "syncIntervalMinutes", 5, 5, 1440);
                        if (currentInterval == 15)
                        {
                            cfg["syncIntervalMinutes"] = 5;
                        }
                        cfg["syncIntervalDefaultMigrated"] = true;
                        configChanged = true;
                    }
                    if (configChanged && persistMigration)
                    {
                        try
                        {
                            SaveConfigDict(cfg, configPath);
                        }
                        catch { }
                    }
                }
            }
            catch { }
            if (!cfg.ContainsKey("windowsVaultEnabled"))
            {
                cfg["windowsVaultEnabled"] = false;
            }
            if (!cfg.ContainsKey("cloudDeletePolicyVersion"))
            {
                cfg["cloudDeletePolicyVersion"] = 2;
            }
            if (!cfg.ContainsKey("deleteDriveBackupOnLocalDelete"))
            {
                cfg["deleteDriveBackupOnLocalDelete"] = false;
            }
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

        public static int GetConfigInt(Dictionary<string, object> cfg, string key, int defaultValue, int minValue, int maxValue)
        {
            int val = defaultValue;
            if (cfg != null && cfg.ContainsKey(key) && cfg[key] != null)
            {
                object raw = cfg[key];
                try
                {
                    if (raw is int)
                    {
                        val = (int)raw;
                    }
                    else if (raw is long)
                    {
                        long lv = (long)raw;
                        if (lv >= int.MinValue && lv <= int.MaxValue) val = (int)lv;
                    }
                    else if (raw is double)
                    {
                        double dv = (double)raw;
                        if (!double.IsNaN(dv) && !double.IsInfinity(dv)) val = (int)Math.Round(dv);
                    }
                    else
                    {
                        int parsed;
                        if (int.TryParse(Convert.ToString(raw, CultureInfo.InvariantCulture), NumberStyles.Integer, CultureInfo.InvariantCulture, out parsed))
                        {
                            val = parsed;
                        }
                    }
                }
                catch { }
            }
            if (val < minValue) return minValue;
            if (val > maxValue) return maxValue;
            return val;
        }

        public static void SaveConfigDict(Dictionary<string, object> cfg)
        {
            SaveConfigDict(cfg, GetConfigPath());
        }

        public static void SaveConfigDict(Dictionary<string, object> cfg, string configPath)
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
                cfg["syncIntervalMinutes"] = 5;
            }
            if (!cfg.ContainsKey("syncIntervalDefaultMigrated"))
            {
                cfg["syncIntervalDefaultMigrated"] = true;
            }
            if (!cfg.ContainsKey("backupDownloadedChapters"))
            {
                cfg["backupDownloadedChapters"] = false;
            }
            cfg["deleteDriveBackupOnLocalDelete"] = false;
            cfg["cloudDeletePolicyVersion"] = 2;
            if (!cfg.ContainsKey("windowsVaultEnabled"))
            {
                cfg["windowsVaultEnabled"] = false;
            }
            if (!cfg.ContainsKey("autoSynopsisEnabled"))
            {
                cfg["autoSynopsisEnabled"] = true;
            }

            JavaScriptSerializer js = new JavaScriptSerializer();
            AtomicWriteText(configPath, js.Serialize(cfg));
        }

        public static void SaveSyncSettings(
            bool? backupDownloadedChapters,
            bool? deleteDriveBackupOnLocalDelete,
            int? autoSyncIntervalMinutes,
            bool? autoSynopsisEnabled)
        {
            Dictionary<string, object> cfg = LoadConfig();
            if (backupDownloadedChapters.HasValue)
            {
                cfg["backupDownloadedChapters"] = backupDownloadedChapters.Value;
            }
            // Policy v2: automatic cloud delete propagation is permanently disabled.
            cfg["deleteDriveBackupOnLocalDelete"] = false;
            cfg["cloudDeletePolicyVersion"] = 2;
            if (autoSyncIntervalMinutes.HasValue)
            {
                int clamped = autoSyncIntervalMinutes.Value;
                if (clamped < 5) clamped = 5;
                if (clamped > 1440) clamped = 1440;
                cfg["syncIntervalMinutes"] = clamped;
                cfg["syncIntervalDefaultMigrated"] = true;
            }
            if (autoSynopsisEnabled.HasValue)
            {
                cfg["autoSynopsisEnabled"] = autoSynopsisEnabled.Value;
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

        public static string BuildBrowserLaunchArgs(string url, string profileDir)
        {
            string safeUrl = (url ?? "").Trim();
            string safeProfile = (profileDir ?? "").Trim();
            if (string.IsNullOrEmpty(safeProfile))
            {
                safeProfile = GetBrowserProfileDir();
            }
            string appArg = safeUrl.IndexOf(' ') >= 0
                ? ("--app=\"" + safeUrl + "\"")
                : ("--app=" + safeUrl);
            return "--user-data-dir=\"" + safeProfile + "\" --class=TachiMeowmi " + appArg;
        }

        public static void OpenReaderWindow(string url)
        {
            string profileDir = GetBrowserProfileDir();
            try { Directory.CreateDirectory(profileDir); } catch { }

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
                    psi.Arguments = BuildBrowserLaunchArgs(url, profileDir);
                    psi.UseShellExecute = false;
                    int spawnedPid = 0;
                    try
                    {
                        Process proc = Process.Start(psi);
                        if (proc != null)
                        {
                            try { spawnedPid = proc.Id; } catch { }
                        }
                    }
                    catch
                    {
                        psi.UseShellExecute = true;
                        Process proc = Process.Start(psi);
                        if (proc != null)
                        {
                            try { spawnedPid = proc.Id; } catch { }
                        }
                    }

                    try
                    {
                        WindowBrandingHelper.ApplyToReaderWindowAsync(spawnedPid, Application.ExecutablePath);
                    }
                    catch { }
                    return;
                }
            }

            ProcessStartInfo fallback = new ProcessStartInfo();
            fallback.FileName = url;
            fallback.UseShellExecute = true;
            Process.Start(fallback);
        }
    }

    static class AppIconLoader
    {
        public const string IconResource = "tachimeowmi.ico";

        // The embedded .ico carries every size Windows asks for, so the window, taskbar and tray stay sharp.
        public static Icon Load()
        {
            try
            {
                using (Stream stream = Assembly.GetExecutingAssembly().GetManifestResourceStream(IconResource))
                {
                    if (stream != null) return new Icon(stream);
                }
            }
            catch { }
            try { return Icon.ExtractAssociatedIcon(Application.ExecutablePath); }
            catch { return SystemIcons.Application; }
        }

        public static Icon Sized(Icon icon, Size size)
        {
            if (icon == null) return null;
            try { return new Icon(icon, size); }
            catch { return icon; }
        }

        // Largest artwork for in-app logos: the 256 px PNG frame, read straight from the embedded .ico.
        public static Bitmap LargeBitmap(Icon fallback)
        {
            try
            {
                using (Stream stream = Assembly.GetExecutingAssembly().GetManifestResourceStream(IconResource))
                {
                    if (stream != null)
                    {
                        byte[] data = new byte[stream.Length];
                        int read = 0;
                        while (read < data.Length)
                        {
                            int got = stream.Read(data, read, data.Length - read);
                            if (got <= 0) break;
                            read += got;
                        }
                        int count = BitConverter.ToUInt16(data, 4);
                        for (int i = 0; i < count; i++)
                        {
                            int entry = 6 + (16 * i);
                            int length = BitConverter.ToInt32(data, entry + 8);
                            int offset = BitConverter.ToInt32(data, entry + 12);
                            if (data[entry] != 0 || data[offset] != 0x89) continue;
                            using (MemoryStream png = new MemoryStream(data, offset, length))
                            using (Image image = Image.FromStream(png))
                            {
                                return new Bitmap(image);
                            }
                        }
                    }
                }
            }
            catch { }
            try { return fallback == null ? null : Sized(fallback, new Size(64, 64)).ToBitmap(); }
            catch { return null; }
        }
    }

    static class ShellIconRefresh
    {
        private const int SHCNE_UPDATEITEM = 0x00002000;
        private const int SHCNE_ASSOCCHANGED = 0x08000000;
        private const uint SHCNF_IDLIST = 0x0000;
        private const uint SHCNF_PATHW = 0x0005;

        [DllImport("shell32.dll", CharSet = CharSet.Unicode)]
        private static extern void SHChangeNotify(int eventId, uint flags, string item1, IntPtr item2);

        [DllImport("shell32.dll")]
        private static extern void SHChangeNotify(int eventId, uint flags, IntPtr item1, IntPtr item2);

        // Windows keeps showing a cached icon for an updated exe; nudge the shell once per new build.
        public static void RunIfExeChanged()
        {
            try
            {
                string exePath = Application.ExecutablePath;
                FileInfo info = new FileInfo(exePath);
                string stamp = info.Length.ToString(CultureInfo.InvariantCulture) + ":" +
                    info.LastWriteTimeUtc.Ticks.ToString(CultureInfo.InvariantCulture);
                string appDir = BridgeHelper.GetAppDir();
                string stampPath = Path.Combine(appDir, "icon-stamp.txt");
                if (File.Exists(stampPath) && File.ReadAllText(stampPath) == stamp) return;

                SHChangeNotify(SHCNE_UPDATEITEM, SHCNF_PATHW, exePath, IntPtr.Zero);
                SHChangeNotify(SHCNE_ASSOCCHANGED, SHCNF_IDLIST, IntPtr.Zero, IntPtr.Zero);
                Directory.CreateDirectory(appDir);
                File.WriteAllText(stampPath, stamp, new UTF8Encoding(false));
            }
            catch (Exception ex)
            {
                BridgeHelper.Log("Icon refresh skipped: " + ex.Message);
            }
        }
    }

    static class WindowBrandingHelper
    {
        private const uint WM_SETICON = 0x0080;
        private const int ICON_SMALL = 0;
        private const int ICON_BIG = 1;
        private const uint SMTO_ABORTIFHUNG = 0x0002;
        private const ushort VT_LPWSTR = 31;
        private const string AppUserModelId = "app.tachimeowmi.desktop";

        private static readonly Guid IID_IPropertyStore = new Guid("886D8EEB-8CF2-4446-8D02-CDBA1DBDCF99");
        private static readonly Guid FMTID_AppUserModel = new Guid("9F4C2855-9F79-4B39-A8D0-E1D42DE1D5F3");

        private static readonly object IconLock = new object();
        private static bool iconsInitialized;
        private static IntPtr cachedSmallIcon = IntPtr.Zero;
        private static IntPtr cachedBigIcon = IntPtr.Zero;

        private delegate bool EnumWindowsProc(IntPtr hwnd, IntPtr lParam);

        [StructLayout(LayoutKind.Sequential, Pack = 4)]
        private struct PropertyKey
        {
            public Guid fmtid;
            public uint pid;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct PropVariant
        {
            public ushort vt;
            public ushort wReserved1;
            public ushort wReserved2;
            public ushort wReserved3;
            public IntPtr p;
            public IntPtr p2;
        }

        [ComImport]
        [Guid("886D8EEB-8CF2-4446-8D02-CDBA1DBDCF99")]
        [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IPropertyStore
        {
            [PreserveSig]
            int GetCount(out uint cProps);

            [PreserveSig]
            int GetAt(uint iProp, out PropertyKey pkey);

            [PreserveSig]
            int GetValue(ref PropertyKey key, out PropVariant pv);

            [PreserveSig]
            int SetValue(ref PropertyKey key, ref PropVariant pv);

            [PreserveSig]
            int Commit();
        }

        [DllImport("user32.dll")]
        private static extern bool EnumWindows(EnumWindowsProc lpEnumFunc, IntPtr lParam);

        [DllImport("user32.dll")]
        private static extern bool IsWindowVisible(IntPtr hWnd);

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        private static extern int GetClassName(IntPtr hWnd, StringBuilder lpClassName, int nMaxCount);

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        private static extern int GetWindowText(IntPtr hWnd, StringBuilder lpString, int nMaxCount);

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        private static extern int GetWindowTextLength(IntPtr hWnd);

        [DllImport("user32.dll")]
        private static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint lpdwProcessId);

        [DllImport("user32.dll", SetLastError = true)]
        private static extern IntPtr SendMessageTimeout(
            IntPtr hWnd,
            uint Msg,
            IntPtr wParam,
            IntPtr lParam,
            uint fuFlags,
            uint uTimeout,
            out IntPtr lpdwResult);

        [DllImport("shell32.dll", CharSet = CharSet.Unicode)]
        private static extern uint ExtractIconEx(
            string lpszFile,
            int nIconIndex,
            IntPtr[] phiconLarge,
            IntPtr[] phiconSmall,
            uint nIcons);

        [DllImport("shell32.dll", PreserveSig = true)]
        private static extern int SHGetPropertyStoreForWindow(
            IntPtr hwnd,
            ref Guid riid,
            [MarshalAs(UnmanagedType.Interface)] out IPropertyStore propertyStore);

        [DllImport("ole32.dll")]
        private static extern int PropVariantClear(ref PropVariant pvar);

        public static void ApplyToReaderWindowAsync(int spawnedPid, string exePath)
        {
            try
            {
                string safeExe = (exePath ?? "").Trim();
                if (string.IsNullOrEmpty(safeExe)) return;

                Thread t = new Thread(delegate()
                {
                    ApplyLoop(spawnedPid, safeExe);
                });
                t.IsBackground = true;
                t.Name = "TachiMeowmiWindowBrand";
                try { t.SetApartmentState(ApartmentState.STA); } catch { }
                t.Start();
            }
            catch { }
        }

        private static void EnsureExeIconsLoaded(string exePath, out IntPtr hSmall, out IntPtr hBig)
        {
            lock (IconLock)
            {
                if (!iconsInitialized)
                {
                    iconsInitialized = true;
                    try
                    {
                        IntPtr[] largeArr = new IntPtr[1];
                        IntPtr[] smallArr = new IntPtr[1];
                        uint extracted = ExtractIconEx(exePath, 0, largeArr, smallArr, 1);
                        if (extracted > 0)
                        {
                            cachedBigIcon = largeArr[0];
                            cachedSmallIcon = smallArr[0];
                        }
                    }
                    catch { }

                    if (cachedBigIcon == IntPtr.Zero || cachedSmallIcon == IntPtr.Zero)
                    {
                        try
                        {
                            Icon fallback = Icon.ExtractAssociatedIcon(exePath);
                            if (fallback != null)
                            {
                                if (cachedBigIcon == IntPtr.Zero) cachedBigIcon = fallback.Handle;
                                if (cachedSmallIcon == IntPtr.Zero) cachedSmallIcon = fallback.Handle;
                            }
                        }
                        catch { }
                    }
                }
                hSmall = cachedSmallIcon;
                hBig = cachedBigIcon;
            }
        }

        private static void ApplyLoop(int spawnedPid, string exePath)
        {
            try
            {
                Stopwatch totalWatch = Stopwatch.StartNew();
                const int maxTotalMs = 15000;

                IntPtr hSmall;
                IntPtr hBig;
                EnsureExeIconsLoaded(exePath, out hSmall, out hBig);

                List<IntPtr> targets = new List<IntPtr>();
                while (totalWatch.ElapsedMilliseconds < 11000)
                {
                    targets = FindChromiumReaderWindows(spawnedPid);
                    if (targets.Count > 0)
                    {
                        break;
                    }
                    Thread.Sleep(250);
                }

                if (targets.Count == 0)
                {
                    return;
                }

                ApplyToTargets(targets, exePath, hSmall, hBig);

                // Re-apply gently at ~1.5s and ~4s so page load / favicon updates do not reset branding.
                int[] delaysMs = new int[] { 1500, 2500 };
                for (int i = 0; i < delaysMs.Length; i++)
                {
                    long remaining = maxTotalMs - totalWatch.ElapsedMilliseconds;
                    if (remaining <= 200) break;
                    int waitMs = (int)Math.Min(delaysMs[i], remaining - 150);
                    if (waitMs > 0)
                    {
                        Thread.Sleep(waitMs);
                    }
                    if (totalWatch.ElapsedMilliseconds >= maxTotalMs) break;

                    List<IntPtr> refreshed = FindChromiumReaderWindows(spawnedPid);
                    if (refreshed.Count > 0)
                    {
                        targets = refreshed;
                    }
                    ApplyToTargets(targets, exePath, hSmall, hBig);
                }
            }
            catch { }
        }

        private static List<IntPtr> FindChromiumReaderWindows(int spawnedPid)
        {
            List<IntPtr> found = new List<IntPtr>();
            try
            {
                EnumWindows(delegate(IntPtr hwnd, IntPtr lParam)
                {
                    try
                    {
                        if (!IsWindowVisible(hwnd)) return true;
                        StringBuilder cls = new StringBuilder(64);
                        int clsLen = GetClassName(hwnd, cls, cls.Capacity);
                        if (clsLen <= 0) return true;
                        if (!string.Equals(cls.ToString(), "Chrome_WidgetWin_1", StringComparison.OrdinalIgnoreCase))
                        {
                            return true;
                        }

                        uint pid = 0;
                        GetWindowThreadProcessId(hwnd, out pid);
                        bool pidMatch = (spawnedPid > 0 && pid == (uint)spawnedPid);

                        bool titleMatch = false;
                        int textLen = GetWindowTextLength(hwnd);
                        if (textLen > 0)
                        {
                            StringBuilder titleBuf = new StringBuilder(Math.Min(textLen + 1, 512));
                            GetWindowText(hwnd, titleBuf, titleBuf.Capacity);
                            string title = titleBuf.ToString();
                            if (title.IndexOf("TachiMeowmi", StringComparison.OrdinalIgnoreCase) >= 0)
                            {
                                titleMatch = true;
                            }
                        }

                        if (pidMatch || titleMatch)
                        {
                            found.Add(hwnd);
                        }
                    }
                    catch { }
                    return true;
                }, IntPtr.Zero);
            }
            catch { }
            return found;
        }

        private static void ApplyToTargets(List<IntPtr> targets, string exePath, IntPtr hSmall, IntPtr hBig)
        {
            for (int i = 0; i < targets.Count; i++)
            {
                IntPtr hwnd = targets[i];
                if (hwnd == IntPtr.Zero) continue;
                ApplyWindowIcon(hwnd, hSmall, hBig);
                ApplyWindowAppUserModel(hwnd, exePath);
            }
        }

        private static void ApplyWindowIcon(IntPtr hwnd, IntPtr hSmall, IntPtr hBig)
        {
            try
            {
                IntPtr ignored;
                if (hSmall != IntPtr.Zero)
                {
                    SendMessageTimeout(hwnd, WM_SETICON, new IntPtr(ICON_SMALL), hSmall, SMTO_ABORTIFHUNG, 1500, out ignored);
                }
                if (hBig != IntPtr.Zero)
                {
                    SendMessageTimeout(hwnd, WM_SETICON, new IntPtr(ICON_BIG), hBig, SMTO_ABORTIFHUNG, 1500, out ignored);
                }
            }
            catch { }
        }

        private static void ApplyWindowAppUserModel(IntPtr hwnd, string exePath)
        {
            IPropertyStore store = null;
            try
            {
                Guid iid = IID_IPropertyStore;
                int hr = SHGetPropertyStoreForWindow(hwnd, ref iid, out store);
                if (hr != 0 || store == null)
                {
                    return;
                }

                SetStringProperty(store, 5, AppUserModelId);
                SetStringProperty(store, 3, exePath + ",0");
                SetStringProperty(store, 4, "TachiMeowmi");
                SetStringProperty(store, 2, "\"" + exePath + "\"");
                store.Commit();
            }
            catch { }
            finally
            {
                if (store != null)
                {
                    try { Marshal.ReleaseComObject(store); } catch { }
                }
            }
        }

        private static void SetStringProperty(IPropertyStore store, uint pid, string value)
        {
            PropertyKey key = new PropertyKey();
            key.fmtid = FMTID_AppUserModel;
            key.pid = pid;

            PropVariant pv = new PropVariant();
            pv.vt = VT_LPWSTR;
            pv.p = Marshal.StringToCoTaskMemUni(value ?? "");
            try
            {
                store.SetValue(ref key, ref pv);
            }
            finally
            {
                try { PropVariantClear(ref pv); } catch { }
            }
        }
    }

    class VaultService
    {
        public const int MinPinLength = 4;
        public const int MaxPinLength = 16;
        public const int DefaultIterations = 100000;
        public const int MinIterations = 50000;
        public const int SaltBytes = 16;
        public const int HashBytes = 32;

        private readonly object vaultLock = new object();
        private readonly string statePath;
        private readonly string syncStateDir;
        private readonly string configPath;
        private readonly JavaScriptSerializer serializer = new JavaScriptSerializer();

        private bool enabled;
        private string pinSaltBase64 = "";
        private string pinHashBase64 = "";
        private int iterations = DefaultIterations;
        private bool acceptedLocalDbCaveat;
        // In-memory ONLY — always false on app start!
        private bool isUnlocked;

        public VaultService()
            : this(BridgeHelper.GetVaultStatePath(), BridgeHelper.GetSyncStateDir(), BridgeHelper.GetConfigPath())
        {
        }

        public VaultService(string statePath, string syncStateDir, string configPath)
        {
            this.statePath = string.IsNullOrEmpty(statePath) ? BridgeHelper.GetVaultStatePath() : statePath;
            this.syncStateDir = string.IsNullOrEmpty(syncStateDir) ? BridgeHelper.GetSyncStateDir() : syncStateDir;
            this.configPath = string.IsNullOrEmpty(configPath) ? BridgeHelper.GetConfigPath() : configPath;
            this.isUnlocked = false;
            LoadStateLocked();
        }

        public static bool ConstantTimeEquals(byte[] a, byte[] b)
        {
            if (a == null || b == null || a.Length != b.Length) return false;
            int diff = 0;
            for (int i = 0; i < a.Length; i++)
            {
                diff |= a[i] ^ b[i];
            }
            return diff == 0;
        }

        public static bool ConstantTimeEquals(string a, string b)
        {
            if (a == null || b == null) return false;
            return ConstantTimeEquals(Encoding.UTF8.GetBytes(a), Encoding.UTF8.GetBytes(b));
        }

        private static byte[] DerivePinHash(string pin, byte[] salt, int iterCount)
        {
            using (Rfc2898DeriveBytes kdf = new Rfc2898DeriveBytes(pin, salt, iterCount))
            {
                return kdf.GetBytes(HashBytes);
            }
        }

        private static byte[] GenerateSalt()
        {
            byte[] salt = new byte[SaltBytes];
            using (RNGCryptoServiceProvider rng = new RNGCryptoServiceProvider())
            {
                rng.GetBytes(salt);
            }
            return salt;
        }

        private void LoadStateLocked()
        {
            enabled = false;
            pinSaltBase64 = "";
            pinHashBase64 = "";
            iterations = DefaultIterations;
            acceptedLocalDbCaveat = false;
            isUnlocked = false;

            if (!File.Exists(statePath)) return;
            try
            {
                string raw = File.ReadAllText(statePath, Encoding.UTF8);
                if (string.IsNullOrWhiteSpace(raw)) return;
                Dictionary<string, object> dict = serializer.Deserialize<Dictionary<string, object>>(raw);
                if (dict == null) return;
                enabled = BridgeHelper.GetConfigBool(dict, "enabled", false);
                pinSaltBase64 = dict.ContainsKey("pinSaltBase64") && dict["pinSaltBase64"] != null
                    ? Convert.ToString(dict["pinSaltBase64"]).Trim() : "";
                pinHashBase64 = dict.ContainsKey("pinHashBase64") && dict["pinHashBase64"] != null
                    ? Convert.ToString(dict["pinHashBase64"]).Trim() : "";
                iterations = BridgeHelper.GetConfigInt(dict, "iterations", DefaultIterations, MinIterations, 2000000);
                acceptedLocalDbCaveat = BridgeHelper.GetConfigBool(dict, "acceptedLocalDbCaveat", false);
                isUnlocked = false;
            }
            catch
            {
                enabled = false;
                pinSaltBase64 = "";
                pinHashBase64 = "";
                iterations = DefaultIterations;
                acceptedLocalDbCaveat = false;
                isUnlocked = false;
            }
        }

        private void SaveStateLocked()
        {
            Dictionary<string, object> dict = new Dictionary<string, object>();
            dict["enabled"] = enabled;
            dict["pinSaltBase64"] = pinSaltBase64 ?? "";
            dict["pinHashBase64"] = pinHashBase64 ?? "";
            dict["iterations"] = iterations < MinIterations ? DefaultIterations : iterations;
            dict["acceptedLocalDbCaveat"] = acceptedLocalDbCaveat;
            BridgeHelper.AtomicWriteText(statePath, serializer.Serialize(dict));
        }

        private void SetWindowsVaultEnabledInConfig(bool flag)
        {
            Dictionary<string, object> cfg = BridgeHelper.LoadConfig(configPath, false);
            cfg["windowsVaultEnabled"] = flag;
            BridgeHelper.SaveConfigDict(cfg, configPath);
        }

        private bool VerifyPinLocked(string pin)
        {
            if (string.IsNullOrEmpty(pin)) return false;
            if (string.IsNullOrEmpty(pinSaltBase64) || string.IsNullOrEmpty(pinHashBase64)) return false;
            try
            {
                byte[] salt = Convert.FromBase64String(pinSaltBase64);
                byte[] expected = Convert.FromBase64String(pinHashBase64);
                int iterCount = iterations < MinIterations ? DefaultIterations : iterations;
                byte[] actual = DerivePinHash(pin, salt, iterCount);
                return ConstantTimeEquals(expected, actual);
            }
            catch
            {
                return false;
            }
        }

        private bool TryLoadHiddenSets(
            out List<string> categoryNamesList,
            out List<string> mangaKeysList,
            out HashSet<string> categoryNamesSet,
            out HashSet<string> mangaKeysSet)
        {
            categoryNamesList = new List<string>();
            mangaKeysList = new List<string>();
            categoryNamesSet = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            mangaKeysSet = new HashSet<string>(StringComparer.Ordinal);

            string path = BridgeHelper.GetVaultHiddenCategoriesPath(syncStateDir);
            if (!File.Exists(path)) return true;

            try
            {
                string raw = File.ReadAllText(path, Encoding.UTF8);
                if (string.IsNullOrWhiteSpace(raw)) return false;
                Dictionary<string, object> root = serializer.Deserialize<Dictionary<string, object>>(raw);
                if (root == null) return false;

                // The bridge always writes both lists. A partial write is not proof of an empty Vault.
                foreach (string field in new string[] { "hiddenCategoryNames", "hiddenMangaKeys" })
                {
                    object values;
                    if (!root.TryGetValue(field, out values) || !(values is System.Collections.IList)) return false;
                    foreach (object item in (System.Collections.IList)values)
                    {
                        string value = item as string;
                        if (string.IsNullOrWhiteSpace(value)) return false;
                        value = value.Trim();
                        if (field == "hiddenCategoryNames")
                        {
                            if (categoryNamesSet.Add(value)) categoryNamesList.Add(value);
                        }
                        else if (mangaKeysSet.Add(value)) mangaKeysList.Add(value);
                    }
                }
                return true;
            }
            catch
            {
                return false;
            }
        }

        public static bool IsMangaHidden(
            string mangaKey,
            IEnumerable<string> categoryNames,
            HashSet<string> hiddenMangaKeys,
            HashSet<string> hiddenCategoryNames)
        {
            string key = (mangaKey ?? "").Trim();
            if (key.Length > 0 && hiddenMangaKeys != null && hiddenMangaKeys.Contains(key))
            {
                return true;
            }
            if (categoryNames != null && hiddenCategoryNames != null && hiddenCategoryNames.Count > 0)
            {
                foreach (string rawCat in categoryNames)
                {
                    if (string.IsNullOrEmpty(rawCat)) continue;
                    string cat = rawCat.Trim();
                    if (cat.Length > 0 && hiddenCategoryNames.Contains(cat))
                    {
                        return true;
                    }
                }
            }
            return false;
        }

        public bool IsEnabledAndUnlocked()
        {
            lock (vaultLock)
            {
                return enabled && isUnlocked;
            }
        }

        public bool HasHiddenEntriesOrUnreadable()
        {
            List<string> catList;
            List<string> keyList;
            HashSet<string> catSet;
            HashSet<string> keySet;
            if (!TryLoadHiddenSets(out catList, out keyList, out catSet, out keySet))
            {
                return true;
            }
            return catSet.Count > 0 || keySet.Count > 0;
        }

        public bool ShouldSkipMangaForBackup(string mangaKey, IEnumerable<string> categoryNames)
        {
            if (IsEnabledAndUnlocked())
            {
                return false;
            }

            List<string> catList;
            List<string> keyList;
            HashSet<string> catSet;
            HashSet<string> keySet;
            if (!TryLoadHiddenSets(out catList, out keyList, out catSet, out keySet))
            {
                // Fail closed when Vault privacy metadata cannot be parsed while disabled/locked.
                return true;
            }
            return IsMangaHidden(mangaKey, categoryNames, keySet, catSet);
        }

        private Dictionary<string, object> BuildStatusLocked()
        {
            List<string> catList;
            List<string> keyList;
            HashSet<string> catSet;
            HashSet<string> keySet;
            bool visibilityVerified = TryLoadHiddenSets(out catList, out keyList, out catSet, out keySet);

            bool hasPin = !string.IsNullOrEmpty(pinSaltBase64) && !string.IsNullOrEmpty(pinHashBase64);
            Dictionary<string, object> status = new Dictionary<string, object>();
            status["visibilityVerified"] = visibilityVerified;
            status["enabled"] = enabled;
            status["hasPin"] = hasPin;
            status["isUnlocked"] = enabled && isUnlocked;
            status["acceptedLocalDbCaveat"] = acceptedLocalDbCaveat;
            status["hiddenCategoryNames"] = catList.ToArray();
            status["hiddenMangaKeys"] = keyList.ToArray();
            return status;
        }

        public Dictionary<string, object> GetStatus()
        {
            lock (vaultLock)
            {
                return BuildStatusLocked();
            }
        }

        public Dictionary<string, object> Setup(
            string pin,
            bool caveatAccepted,
            out int httpStatus,
            out string code,
            out string error)
        {
            httpStatus = 200;
            code = null;
            error = null;

            if (!caveatAccepted)
            {
                httpStatus = 400;
                code = "CAVEAT_REQUIRED";
                error = "You must acknowledge the local database privacy caveat before enabling Vault.";
                return GetStatus();
            }

            string candidatePin = pin ?? "";
            if (candidatePin.Length < MinPinLength || candidatePin.Length > MaxPinLength)
            {
                httpStatus = 400;
                code = "INVALID_PIN_FORMAT";
                error = "Vault PIN must be between 4 and 16 characters.";
                return GetStatus();
            }

            byte[] salt = GenerateSalt();
            byte[] hash = DerivePinHash(candidatePin, salt, DefaultIterations);

            lock (vaultLock)
            {
                enabled = true;
                pinSaltBase64 = Convert.ToBase64String(salt);
                pinHashBase64 = Convert.ToBase64String(hash);
                iterations = DefaultIterations;
                acceptedLocalDbCaveat = true;
                SaveStateLocked();
                SetWindowsVaultEnabledInConfig(true);
                isUnlocked = true;
                return BuildStatusLocked();
            }
        }

        public Dictionary<string, object> Unlock(
            string pin,
            out int httpStatus,
            out string code,
            out string error)
        {
            httpStatus = 200;
            code = null;
            error = null;

            lock (vaultLock)
            {
                bool hasPin = !string.IsNullOrEmpty(pinSaltBase64) && !string.IsNullOrEmpty(pinHashBase64);
                if (!enabled || !hasPin)
                {
                    httpStatus = 400;
                    code = "VAULT_NOT_CONFIGURED";
                    error = "Vault is not enabled yet.";
                    return BuildStatusLocked();
                }

                if (!VerifyPinLocked(pin ?? ""))
                {
                    httpStatus = 403;
                    code = "INVALID_PIN";
                    error = "Incorrect Vault PIN.";
                    return BuildStatusLocked();
                }

                isUnlocked = true;
                return BuildStatusLocked();
            }
        }

        public Dictionary<string, object> Lock()
        {
            lock (vaultLock)
            {
                isUnlocked = false;
                return BuildStatusLocked();
            }
        }

        public Dictionary<string, object> Disable(
            string pin,
            out int httpStatus,
            out string code,
            out string error)
        {
            httpStatus = 200;
            code = null;
            error = null;

            lock (vaultLock)
            {
                bool hasPin = !string.IsNullOrEmpty(pinSaltBase64) && !string.IsNullOrEmpty(pinHashBase64);
                if (hasPin && !VerifyPinLocked(pin ?? ""))
                {
                    httpStatus = 403;
                    code = "INVALID_PIN";
                    error = "Incorrect Vault PIN.";
                    return BuildStatusLocked();
                }

                enabled = false;
                isUnlocked = false;
                pinSaltBase64 = "";
                pinHashBase64 = "";
                acceptedLocalDbCaveat = false;
                SaveStateLocked();
                SetWindowsVaultEnabledInConfig(false);
                return BuildStatusLocked();
            }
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
        private readonly VaultService vaultService;
        private SupabaseLiveService supabaseService;
        private bool autoSync;
        private bool isBusy;
        private bool disposed;
        private string statusText;
        private string lastSyncedAt;
        private string lastError = "";
        private int autoSyncIntervalMinutes = 5;
        private System.Threading.Timer autoSyncTimer;

        private bool backupIsRunning;
        private int backupTotalQueued;
        private int backupCompletedCount;
        private string backupCurrentTitle = "";
        private string backupCurrentChapter = "";
        private string backupStatusText = "";
        private string backupLastError = "";
        private string backupLastCompletedAt = "";

        public VaultService Vault
        {
            get { return vaultService; }
        }

        public void SetSupabaseService(SupabaseLiveService service)
        {
            lock (stateLock)
            {
                this.supabaseService = service;
            }
        }

        public void TriggerRealtimeSyncIfAllowed()
        {
            ThreadPool.QueueUserWorkItem(delegate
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
            });
        }

        public SyncService()
            : this(new VaultService())
        {
        }

        public SyncService(VaultService vaultService)
        {
            this.vaultService = vaultService ?? new VaultService();
            Dictionary<string, object> state = BridgeHelper.LoadLauncherState();
            autoSync = (bool)state["autoSync"];
            lastSyncedAt = Convert.ToString(state["lastSyncedAt"]);
            statusText = BuildIdleStatusText();

            Dictionary<string, object> cfg = BridgeHelper.LoadConfig();
            autoSyncIntervalMinutes = BridgeHelper.GetConfigInt(cfg, "syncIntervalMinutes", 5, 5, 1440);
            int intervalMs = autoSyncIntervalMinutes * 60 * 1000;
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
                SupabaseLiveService sbToClear;
                lock (stateLock)
                {
                    sbToClear = supabaseService;
                    lastSyncedAt = "";
                    lastError = "";
                    statusText = BuildIdleStatusText();
                }
                if (sbToClear != null)
                {
                    sbToClear.ClearSession();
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

        public SyncCommandResult UpdateSyncSettings(
            bool? backupDownloadedChapters,
            bool? deleteDriveBackupOnLocalDelete,
            int? autoSyncIntervalMinutes,
            bool? autoSynopsisEnabled)
        {
            SyncCommandResult res = new SyncCommandResult();
            if (deleteDriveBackupOnLocalDelete.HasValue && deleteDriveBackupOnLocalDelete.Value)
            {
                res.Ok = false;
                res.HttpStatus = 400;
                res.Code = "CLOUD_DELETE_DISABLED";
                res.Error = "Automatic cloud delete propagation is disabled in this version. Use explicit Trash actions instead.";
                res.Status = GetStatusSnapshot();
                return res;
            }
            try
            {
                int? clampedInterval = null;
                if (autoSyncIntervalMinutes.HasValue)
                {
                    int v = autoSyncIntervalMinutes.Value;
                    if (v < 5) v = 5;
                    if (v > 1440) v = 1440;
                    clampedInterval = v;
                }

                BridgeHelper.SaveSyncSettings(
                    backupDownloadedChapters,
                    false,
                    clampedInterval,
                    autoSynopsisEnabled);

                if (clampedInterval.HasValue)
                {
                    lock (stateLock)
                    {
                        this.autoSyncIntervalMinutes = clampedInterval.Value;
                        if (!disposed && autoSyncTimer != null)
                        {
                            int intervalMs = clampedInterval.Value * 60 * 1000;
                            try
                            {
                                autoSyncTimer.Change(intervalMs, intervalMs);
                            }
                            catch { }
                        }
                    }
                }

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

        public static Dictionary<string, object> BuildBackupStatus(
            bool isRunning,
            int backedUpCount,
            int totalQueued,
            int completedCount,
            string currentTitle,
            string currentChapter,
            string statusText,
            string lastError,
            string lastCompletedAt,
            bool hasDriveFileScope,
            bool backupDownloadedChapters)
        {
            Dictionary<string, object> backup = new Dictionary<string, object>();
            backup["isRunning"] = isRunning;
            backup["backedUpCount"] = backedUpCount < 0 ? 0 : backedUpCount;
            backup["totalQueued"] = totalQueued < 0 ? 0 : totalQueued;
            backup["completedCount"] = completedCount < 0 ? 0 : completedCount;
            backup["currentTitle"] = currentTitle ?? "";
            backup["currentChapter"] = currentChapter ?? "";
            backup["statusText"] = statusText ?? "";
            backup["lastError"] = lastError ?? "";
            backup["lastCompletedAt"] = lastCompletedAt ?? "";
            backup["hasDriveFileScope"] = hasDriveFileScope;
            backup["backupDownloadedChapters"] = backupDownloadedChapters;
            return backup;
        }

        public Dictionary<string, object> GetBackupStatusSnapshot()
        {
            Dictionary<string, object> cfg = BridgeHelper.LoadConfig();
            lock (stateLock)
            {
                return BuildBackupStatusLocked(cfg);
            }
        }

        private Dictionary<string, object> BuildBackupStatusLocked(Dictionary<string, object> cfg)
        {
            int backedUp = CountBackedUpChapters();
            bool hasScope = BridgeHelper.HasDriveFileScope();
            bool backupEnabled = BridgeHelper.GetConfigBool(cfg, "backupDownloadedChapters", false);
            return BuildBackupStatus(
                backupIsRunning,
                backedUp,
                backupTotalQueued,
                backupCompletedCount,
                backupCurrentTitle,
                backupCurrentChapter,
                backupStatusText,
                backupLastError,
                backupLastCompletedAt,
                hasScope,
                backupEnabled);
        }

        private static Dictionary<string, object> ReadBackupEntriesMap()
        {
            string path = BridgeHelper.GetDriveBackupsIndexPath();
            if (!File.Exists(path)) return null;
            try
            {
                string raw = File.ReadAllText(path, Encoding.UTF8);
                if (string.IsNullOrWhiteSpace(raw)) return null;
                JavaScriptSerializer js = new JavaScriptSerializer();
                js.MaxJsonLength = 8 * 1024 * 1024;
                Dictionary<string, object> root = js.Deserialize<Dictionary<string, object>>(raw);
                if (root == null) return null;
                if (root.ContainsKey("entries") && root["entries"] is Dictionary<string, object>)
                {
                    return (Dictionary<string, object>)root["entries"];
                }
                return root;
            }
            catch
            {
                return null;
            }
        }

        private static int CountBackedUpChapters()
        {
            Dictionary<string, object> map = ReadBackupEntriesMap();
            if (map == null) return 0;
            int count = 0;
            foreach (KeyValuePair<string, object> kv in map)
            {
                if (kv.Value is Dictionary<string, object>)
                {
                    count++;
                }
            }
            return count;
        }

        private static HashSet<string> LoadBackedUpChapterHashes()
        {
            HashSet<string> hashes = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            Dictionary<string, object> map = ReadBackupEntriesMap();
            if (map == null) return hashes;
            foreach (KeyValuePair<string, object> kv in map)
            {
                Dictionary<string, object> entry = kv.Value as Dictionary<string, object>;
                if (entry == null) continue;
                if (!string.IsNullOrEmpty(kv.Key))
                {
                    hashes.Add(kv.Key);
                }
                if (entry.ContainsKey("chapterHash") && entry["chapterHash"] != null)
                {
                    string chHash = Convert.ToString(entry["chapterHash"]).Trim();
                    if (chHash.Length > 0) hashes.Add(chHash);
                }
            }
            return hashes;
        }

        private class DownloadedChapterItem
        {
            public int ChapterId;
            public string MangaKey;
            public string MangaTitle;
            public string ChapterName;
            public string ChapterHash;
            public List<string> CategoryNames;
        }

        public bool StartBackupAll(
            out int httpStatus,
            out string code,
            out string error,
            out Dictionary<string, object> backupSnapshot)
        {
            httpStatus = 200;
            code = null;
            error = null;

            if (!BridgeHelper.HasValidTokens())
            {
                httpStatus = 400;
                code = "NOT_SIGNED_IN";
                error = "Sign in with Google first.";
                backupSnapshot = GetBackupStatusSnapshot();
                return false;
            }
            if (!BridgeHelper.HasDriveFileScope())
            {
                httpStatus = 400;
                code = "MISSING_DRIVE_SCOPE";
                error = "Sign in again to grant Google Drive file access for chapter backups.";
                backupSnapshot = GetBackupStatusSnapshot();
                return false;
            }

            Dictionary<string, object> cfg = BridgeHelper.LoadConfig();
            lock (stateLock)
            {
                if (backupIsRunning)
                {
                    httpStatus = 409;
                    code = "BACKUP_BUSY";
                    error = "A chapter backup is already running.";
                    backupSnapshot = BuildBackupStatusLocked(cfg);
                    return false;
                }
                backupIsRunning = true;
                backupTotalQueued = 0;
                backupCompletedCount = 0;
                backupCurrentTitle = "";
                backupCurrentChapter = "";
                backupLastError = "";
                backupStatusText = "Scanning downloaded chapters...";
                backupSnapshot = BuildBackupStatusLocked(cfg);
            }

            Thread worker = new Thread(RunBackupAllWorker);
            worker.IsBackground = true;
            worker.Name = "TachiMeowmiDriveBackupAll";
            worker.Start();
            return true;
        }

        private void RunBackupAllWorker()
        {
            int succeeded = 0;
            int failed = 0;
            string lastErr = "";

            try
            {
                Dictionary<string, object> cfg = BridgeHelper.LoadConfig();
                List<DownloadedChapterItem> downloaded = FetchDownloadedChaptersFromSuwayomi(cfg);
                HashSet<string> existingHashes = LoadBackedUpChapterHashes();

                List<DownloadedChapterItem> pending = new List<DownloadedChapterItem>();
                int skippedVault = 0;
                for (int i = 0; i < downloaded.Count; i++)
                {
                    DownloadedChapterItem item = downloaded[i];
                    if (vaultService.ShouldSkipMangaForBackup(item.MangaKey, item.CategoryNames))
                    {
                        skippedVault++;
                        continue;
                    }
                    if (string.IsNullOrEmpty(item.ChapterHash) || !existingHashes.Contains(item.ChapterHash))
                    {
                        pending.Add(item);
                    }
                }

                lock (stateLock)
                {
                    backupTotalQueued = pending.Count;
                    backupCompletedCount = 0;
                    if (pending.Count == 0)
                    {
                        backupStatusText = skippedVault > 0
                            ? "All visible downloaded chapters are already backed up."
                            : "All downloaded chapters are already backed up.";
                    }
                    else
                    {
                        backupStatusText = string.Format("Queued {0} chapter(s) for Drive backup...", pending.Count);
                    }
                }

                if (pending.Count > 0)
                {
                    BridgeHelper.ExtractBridgeResources();
                    string pythonExe = EnsurePythonEmbeddedOrSystem();

                    for (int i = 0; i < pending.Count; i++)
                    {
                        bool stop;
                        lock (stateLock) { stop = disposed; }
                        if (stop) break;

                        DownloadedChapterItem item = pending[i];
                        lock (stateLock)
                        {
                            backupCurrentTitle = item.MangaTitle ?? "";
                            backupCurrentChapter = item.ChapterName ?? "";
                            backupStatusText = string.Format(
                                "Backing up {0} of {1}: {2}",
                                i + 1,
                                pending.Count,
                                string.IsNullOrEmpty(item.MangaTitle) ? ("Chapter " + item.ChapterId) : item.MangaTitle);
                        }

                        // Wait briefly if a sync operation is momentarily holding isBusy
                        int waitLoops = 0;
                        bool acquiredBusy = false;
                        while (waitLoops < 60)
                        {
                            lock (stateLock)
                            {
                                if (disposed) break;
                                if (!isBusy)
                                {
                                    isBusy = true;
                                    acquiredBusy = true;
                                    break;
                                }
                            }
                            Thread.Sleep(500);
                            waitLoops++;
                        }

                        if (!acquiredBusy)
                        {
                            failed++;
                            lastErr = "Skipped chapter because another sync operation stayed busy.";
                            lock (stateLock) { backupLastError = lastErr; }
                            continue;
                        }

                        try
                        {
                            ExecuteBackupChapterProcess(pythonExe, item.ChapterId);
                            succeeded++;
                            lock (stateLock)
                            {
                                backupCompletedCount = succeeded;
                            }
                        }
                        catch (Exception ex)
                        {
                            failed++;
                            lastErr = ex.Message;
                            BridgeHelper.Log("Backup-all failed for chapter " + item.ChapterId + ": " + ex.Message);
                            lock (stateLock)
                            {
                                backupLastError = lastErr;
                            }
                        }
                        finally
                        {
                            lock (stateLock)
                            {
                                isBusy = false;
                            }
                        }
                    }
                }

                string finishedAt = DateTime.UtcNow.ToString("yyyy-MM-ddTHH:mm:ssZ");
                lock (stateLock)
                {
                    backupCurrentTitle = "";
                    backupCurrentChapter = "";
                    backupLastCompletedAt = finishedAt;
                    if (pending.Count == 0)
                    {
                        backupStatusText = "All downloaded chapters are already backed up.";
                        backupLastError = "";
                    }
                    else if (failed == 0)
                    {
                        backupStatusText = string.Format("Backed up {0} chapter(s) to Google Drive.", succeeded);
                        backupLastError = "";
                    }
                    else
                    {
                        backupStatusText = string.Format("Backed up {0} of {1} chapter(s) ({2} failed).", succeeded, pending.Count, failed);
                        backupLastError = lastErr;
                    }
                }
            }
            catch (Exception ex)
            {
                BridgeHelper.Log("Backup-all worker failed: " + ex.Message);
                lock (stateLock)
                {
                    backupCurrentTitle = "";
                    backupCurrentChapter = "";
                    backupLastError = ex.Message;
                    backupStatusText = "Backup failed: " + ex.Message;
                }
            }
            finally
            {
                lock (stateLock)
                {
                    backupIsRunning = false;
                }
            }
        }

        private static List<DownloadedChapterItem> FetchDownloadedChaptersFromSuwayomi(Dictionary<string, object> cfg)
        {
            List<DownloadedChapterItem> items = new List<DownloadedChapterItem>();
            string baseUrl = BridgeHelper.GetSuwayomiBaseUrl().TrimEnd('/');
            string gqlUrl = baseUrl + "/api/graphql";

            string query1 =
                "{\"query\":\"{ chapters(condition: { isDownloaded: true }) { nodes { id url name chapterNumber isDownloaded manga { id sourceId url title source { id } categories { nodes { name } } } } } }\"}";
            Dictionary<string, object> resp1 = PostSuwayomiGraphQL(gqlUrl, query1, cfg);
            Dictionary<string, object> data1 = resp1 != null && resp1.ContainsKey("data")
                ? resp1["data"] as Dictionary<string, object> : null;
            Dictionary<string, object> chaptersObj = data1 != null && data1.ContainsKey("chapters")
                ? data1["chapters"] as Dictionary<string, object> : null;

            if (chaptersObj != null && chaptersObj.ContainsKey("nodes") && chaptersObj["nodes"] is System.Collections.IEnumerable)
            {
                foreach (object nodeObj in (System.Collections.IEnumerable)chaptersObj["nodes"])
                {
                    Dictionary<string, object> ch = nodeObj as Dictionary<string, object>;
                    if (ch == null) continue;
                    Dictionary<string, object> manga = ch.ContainsKey("manga") ? ch["manga"] as Dictionary<string, object> : null;
                    AddDownloadedChapterIfValid(items, manga, ch);
                }
                return items;
            }

            // Fallback query through in-library mangas
            string query2 =
                "{\"query\":\"{ mangas(condition: { inLibrary: true }) { nodes { id sourceId url title source { id } categories { nodes { name } } chapters { nodes { id url name chapterNumber isDownloaded } } } } }\"}";
            Dictionary<string, object> resp2 = PostSuwayomiGraphQL(gqlUrl, query2, cfg);
            Dictionary<string, object> data2 = resp2 != null && resp2.ContainsKey("data")
                ? resp2["data"] as Dictionary<string, object> : null;
            Dictionary<string, object> mangasObj = data2 != null && data2.ContainsKey("mangas")
                ? data2["mangas"] as Dictionary<string, object> : null;

            if (mangasObj != null && mangasObj.ContainsKey("nodes") && mangasObj["nodes"] is System.Collections.IEnumerable)
            {
                foreach (object mObj in (System.Collections.IEnumerable)mangasObj["nodes"])
                {
                    Dictionary<string, object> manga = mObj as Dictionary<string, object>;
                    if (manga == null) continue;
                    Dictionary<string, object> chConn = manga.ContainsKey("chapters") ? manga["chapters"] as Dictionary<string, object> : null;
                    if (chConn == null || !chConn.ContainsKey("nodes") || !(chConn["nodes"] is System.Collections.IEnumerable)) continue;
                    foreach (object cObj in (System.Collections.IEnumerable)chConn["nodes"])
                    {
                        Dictionary<string, object> ch = cObj as Dictionary<string, object>;
                        if (ch == null) continue;
                        AddDownloadedChapterIfValid(items, manga, ch);
                    }
                }
            }

            return items;
        }

        private static List<string> ExtractCategoryNames(Dictionary<string, object> manga)
        {
            List<string> names = new List<string>();
            if (manga == null || !manga.ContainsKey("categories")) return names;
            Dictionary<string, object> catsObj = manga["categories"] as Dictionary<string, object>;
            if (catsObj == null || !catsObj.ContainsKey("nodes") || !(catsObj["nodes"] is System.Collections.IEnumerable))
            {
                return names;
            }
            foreach (object nodeObj in (System.Collections.IEnumerable)catsObj["nodes"])
            {
                Dictionary<string, object> cat = nodeObj as Dictionary<string, object>;
                if (cat == null || !cat.ContainsKey("name") || cat["name"] == null) continue;
                string name = Convert.ToString(cat["name"]).Trim();
                if (name.Length > 0) names.Add(name);
            }
            return names;
        }

        private static string ExtractMangaKey(Dictionary<string, object> manga)
        {
            if (manga == null) return "";
            string mangaUrl = manga.ContainsKey("url") && manga["url"] != null ? Convert.ToString(manga["url"]) : "";
            if (string.IsNullOrEmpty(mangaUrl)) return "";

            string sourceIdStr = "";
            if (manga.ContainsKey("sourceId") && manga["sourceId"] != null)
            {
                sourceIdStr = Convert.ToString(manga["sourceId"], CultureInfo.InvariantCulture).Trim();
            }
            if (string.IsNullOrEmpty(sourceIdStr) || sourceIdStr == "0")
            {
                Dictionary<string, object> srcObj = manga.ContainsKey("source") ? manga["source"] as Dictionary<string, object> : null;
                if (srcObj != null && srcObj.ContainsKey("id") && srcObj["id"] != null)
                {
                    sourceIdStr = Convert.ToString(srcObj["id"], CultureInfo.InvariantCulture).Trim();
                }
            }
            if (string.IsNullOrEmpty(sourceIdStr)) sourceIdStr = "0";
            return sourceIdStr + "|" + mangaUrl;
        }

        private static bool FetchChapterVaultMetadata(
            int chapterId,
            Dictionary<string, object> cfg,
            out string mangaKey,
            out List<string> categoryNames)
        {
            mangaKey = "";
            categoryNames = new List<string>();
            try
            {
                string baseUrl = BridgeHelper.GetSuwayomiBaseUrl().TrimEnd('/');
                string gqlUrl = baseUrl + "/api/graphql";
                string query = "{\"query\":\"{ chapter(id: " + chapterId.ToString(CultureInfo.InvariantCulture) +
                    ") { id manga { id sourceId url source { id } categories { nodes { name } } } } }\"}";
                Dictionary<string, object> resp = PostSuwayomiGraphQL(gqlUrl, query, cfg);
                Dictionary<string, object> data = resp != null && resp.ContainsKey("data")
                    ? resp["data"] as Dictionary<string, object> : null;
                Dictionary<string, object> chapter = data != null && data.ContainsKey("chapter")
                    ? data["chapter"] as Dictionary<string, object> : null;
                Dictionary<string, object> manga = chapter != null && chapter.ContainsKey("manga")
                    ? chapter["manga"] as Dictionary<string, object> : null;
                if (manga == null) return false;
                mangaKey = ExtractMangaKey(manga);
                categoryNames = ExtractCategoryNames(manga);
                return mangaKey.Length > 0;
            }
            catch
            {
                return false;
            }
        }

        private static void AddDownloadedChapterIfValid(
            List<DownloadedChapterItem> items,
            Dictionary<string, object> manga,
            Dictionary<string, object> ch)
        {
            if (manga == null || ch == null) return;
            bool isDownloaded = ch.ContainsKey("isDownloaded") && ch["isDownloaded"] is bool && (bool)ch["isDownloaded"];
            if (!isDownloaded) return;

            int chId = 0;
            if (ch.ContainsKey("id") && ch["id"] != null)
            {
                int.TryParse(Convert.ToString(ch["id"], CultureInfo.InvariantCulture), NumberStyles.Integer, CultureInfo.InvariantCulture, out chId);
            }
            if (chId <= 0) return;

            string chUrl = ch.ContainsKey("url") && ch["url"] != null ? Convert.ToString(ch["url"]) : "";
            string mangaKey = ExtractMangaKey(manga);
            if (string.IsNullOrEmpty(chUrl) || string.IsNullOrEmpty(mangaKey)) return;

            DownloadedChapterItem item = new DownloadedChapterItem();
            item.ChapterId = chId;
            item.MangaKey = mangaKey;
            item.MangaTitle = manga.ContainsKey("title") && manga["title"] != null ? Convert.ToString(manga["title"]) : "";
            item.ChapterName = ch.ContainsKey("name") && ch["name"] != null ? Convert.ToString(ch["name"]) : ("Chapter " + chId);
            item.ChapterHash = DriveLibraryService.ComputeChapterHash(mangaKey, chUrl);
            item.CategoryNames = ExtractCategoryNames(manga);
            items.Add(item);
        }

        private static Dictionary<string, object> PostSuwayomiGraphQL(string gqlUrl, string jsonBody, Dictionary<string, object> cfg)
        {
            HttpWebRequest req = (HttpWebRequest)WebRequest.Create(gqlUrl);
            req.Method = "POST";
            req.ContentType = "application/json";
            req.Timeout = 30000;
            req.ReadWriteTimeout = 30000;

            string authMode = cfg != null && cfg.ContainsKey("suwayomiAuthMode") && cfg["suwayomiAuthMode"] != null
                ? Convert.ToString(cfg["suwayomiAuthMode"]).Trim() : "NONE";
            if (string.Equals(authMode, "BASIC_AUTH", StringComparison.OrdinalIgnoreCase))
            {
                string user = cfg.ContainsKey("suwayomiUsername") && cfg["suwayomiUsername"] != null ? Convert.ToString(cfg["suwayomiUsername"]) : "";
                string pass = cfg.ContainsKey("suwayomiPassword") && cfg["suwayomiPassword"] != null ? Convert.ToString(cfg["suwayomiPassword"]) : "";
                string basic = Convert.ToBase64String(Encoding.UTF8.GetBytes(user + ":" + pass));
                req.Headers["Authorization"] = "Basic " + basic;
            }

            byte[] payloadBytes = Encoding.UTF8.GetBytes(jsonBody);
            req.ContentLength = payloadBytes.Length;
            using (Stream reqStream = req.GetRequestStream())
            {
                reqStream.Write(payloadBytes, 0, payloadBytes.Length);
            }

            using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
            using (StreamReader sr = new StreamReader(resp.GetResponseStream(), Encoding.UTF8))
            {
                string text = sr.ReadToEnd();
                JavaScriptSerializer js = new JavaScriptSerializer();
                js.MaxJsonLength = 16 * 1024 * 1024;
                return js.Deserialize<Dictionary<string, object>>(text);
            }
        }

        private string ExecuteBackupChapterProcess(string pythonExe, int chapterId)
        {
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

                return !string.IsNullOrEmpty(summary) ? summary : "Chapter backed up to Google Drive.";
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

            if (!vaultService.IsEnabledAndUnlocked())
            {
                Dictionary<string, object> cfg = BridgeHelper.LoadConfig();
                string chMangaKey;
                List<string> chCategories;
                bool metaOk = FetchChapterVaultMetadata(chapterId, cfg, out chMangaKey, out chCategories);
                if (metaOk)
                {
                    if (vaultService.ShouldSkipMangaForBackup(chMangaKey, chCategories))
                    {
                        res.Ok = false;
                        res.HttpStatus = 403;
                        res.Code = "VAULT_LOCKED";
                        res.Error = "This manga is protected by Vault. Unlock Vault to back up its chapters.";
                        res.Summary = "";
                        res.Status = GetStatusSnapshot();
                        return res;
                    }
                }
                else if (vaultService.HasHiddenEntriesOrUnreadable())
                {
                    res.Ok = false;
                    res.HttpStatus = 503;
                    res.Code = "VAULT_CHECK_FAILED";
                    res.Error = "Could not verify Vault privacy status for this chapter.";
                    res.Summary = "";
                    res.Status = GetStatusSnapshot();
                    return res;
                }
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
                string okSummary = ExecuteBackupChapterProcess(pythonExe, chapterId);
                lock (stateLock)
                {
                    lastError = "";
                    statusText = okSummary;
                }
                res.Ok = true;
                res.HttpStatus = 200;
                res.Summary = okSummary;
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

        public static bool IsValidConfirmRemovalToken(string token)
        {
            if (string.IsNullOrEmpty(token) || token.Length > 128) return false;
            for (int i = 0; i < token.Length; i++)
            {
                char c = token[i];
                bool ok = (c >= 'A' && c <= 'Z') ||
                          (c >= 'a' && c <= 'z') ||
                          (c >= '0' && c <= '9') ||
                          c == '_' || c == '-';
                if (!ok) return false;
            }
            return true;
        }

        public SyncCommandResult RunBridgeCommand(string command)
        {
            return RunBridgeCommand(command, null);
        }

        public SyncCommandResult RunBridgeCommand(string command, string confirmRemovalToken)
        {
            SyncCommandResult res = new SyncCommandResult();
            Dictionary<string, object> cfg = BridgeHelper.LoadConfig();
            string safeConfirmToken = (confirmRemovalToken ?? "").Trim();
            if (safeConfirmToken.Length > 0 && !IsValidConfirmRemovalToken(safeConfirmToken))
            {
                res.Ok = false;
                res.HttpStatus = 400;
                res.Code = "INVALID_TOKEN";
                res.Error = "Invalid removal confirmation token.";
                res.Summary = "";
                res.Status = GetStatusSnapshot();
                return res;
            }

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
                if (string.Equals(command, "sync", StringComparison.Ordinal) && safeConfirmToken.Length > 0)
                {
                    psi.Arguments = psi.Arguments + " --confirm-removal-token " + safeConfirmToken;
                }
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
                    if (command == "login")
                    {
                        SupabaseLiveService sbToStart;
                        lock (stateLock)
                        {
                            sbToStart = supabaseService;
                        }
                        if (sbToStart != null)
                        {
                            sbToStart.Start();
                        }
                    }
                    else if (command == "sync")
                    {
                        BridgeHelper.SaveLauncherState(currentAuto, savedTime);
                        SupabaseLiveService sbToNotify;
                        lock (stateLock)
                        {
                            sbToNotify = supabaseService;
                        }
                        if (sbToNotify != null)
                        {
                            sbToNotify.Start();
                            long epochMs = (long)(DateTime.UtcNow - new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)).TotalMilliseconds;
                            sbToNotify.PublishDriveSyncedPulseAsync(epochMs);
                        }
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
            Dictionary<string, object> lastSummary = BridgeHelper.LoadLastSyncSummary();
            string oldWriterWarning = "";
            if (lastSummary != null && lastSummary.ContainsKey("oldWriterWarning") && lastSummary["oldWriterWarning"] != null)
            {
                oldWriterWarning = Convert.ToString(lastSummary["oldWriterWarning"]);
            }

            Dictionary<string, object> status = new Dictionary<string, object>();
            status["available"] = true;
            status["hasCredentials"] = BridgeHelper.HasValidClientId(cfg);
            status["usingBuiltInCredentials"] = BridgeHelper.IsUsingBuiltInCredentials(cfg);
            status["isSignedIn"] = BridgeHelper.HasValidTokens();
            status["hasDriveFileScope"] = BridgeHelper.HasDriveFileScope();
            status["backupDownloadedChapters"] = BridgeHelper.GetConfigBool(cfg, "backupDownloadedChapters", false);
            status["deleteDriveBackupOnLocalDelete"] = false;
            status["cloudDeletePolicyVersion"] = 2;
            status["windowsVaultEnabled"] = BridgeHelper.GetConfigBool(cfg, "windowsVaultEnabled", false);
            status["autoSync"] = autoSync;
            status["autoSyncIntervalMinutes"] = BridgeHelper.GetConfigInt(cfg, "syncIntervalMinutes", autoSyncIntervalMinutes, 5, 1440);
            status["autoSynopsisEnabled"] = BridgeHelper.GetConfigBool(cfg, "autoSynopsisEnabled", true);
            status["isBusy"] = isBusy;
            status["statusText"] = statusText ?? "";
            status["lastSyncedAt"] = lastSyncedAt ?? "";
            status["clientIdMasked"] = BridgeHelper.MaskClientId(cfg);
            status["lastError"] = lastError ?? "";
            status["summary"] = lastSummary;
            status["oldWriterWarning"] = oldWriterWarning;
            status["pendingRemovalReview"] = BridgeHelper.LoadPendingRemovalReview();
            status["backupStatus"] = BuildBackupStatusLocked(cfg);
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
            return DriveRequestText(method, url, null, null, allowRetry401, out statusCode);
        }

        private string DriveRequestText(
            string method,
            string url,
            string requestBody,
            string contentType,
            bool allowRetry401,
            out int statusCode)
        {
            string token = GetValidAccessToken(false);
            string body = ExecuteDriveTextRequest(method, url, token, requestBody, contentType, out statusCode);
            if (statusCode == 401 && allowRetry401)
            {
                token = GetValidAccessToken(true);
                body = ExecuteDriveTextRequest(method, url, token, requestBody, contentType, out statusCode);
            }
            return body;
        }

        private static string ExecuteDriveTextRequest(
            string method,
            string url,
            string bearerToken,
            string requestBody,
            string contentType,
            out int statusCode)
        {
            HttpWebRequest req = (HttpWebRequest)WebRequest.Create(url);
            req.Method = method;
            req.UserAgent = "TachiMeowmi-Windows-Launcher/2.0";
            req.Headers["Authorization"] = "Bearer " + bearerToken;
            req.Timeout = 30000;
            req.ReadWriteTimeout = 30000;

            if (requestBody != null)
            {
                byte[] bytes = Encoding.UTF8.GetBytes(requestBody);
                req.ContentType = string.IsNullOrEmpty(contentType) ? "application/json; charset=utf-8" : contentType;
                req.ContentLength = bytes.Length;
                using (Stream reqStream = req.GetRequestStream())
                {
                    reqStream.Write(bytes, 0, bytes.Length);
                }
            }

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

        public static bool ValidateTrashTargetMetadata(
            Dictionary<string, object> fileMeta,
            string expectedChapterHash,
            string expectedMangaKey,
            out string error)
        {
            error = null;
            if (fileMeta == null)
            {
                error = "Google Drive did not return file metadata for verification.";
                return false;
            }
            if (fileMeta.ContainsKey("trashed") && fileMeta["trashed"] is bool && (bool)fileMeta["trashed"])
            {
                error = "This Drive backup file is already in Trash.";
                return false;
            }

            Dictionary<string, object> capabilities = GetDict(fileMeta, "capabilities");
            bool canTrash = capabilities != null &&
                capabilities.ContainsKey("canTrash") &&
                capabilities["canTrash"] is bool &&
                (bool)capabilities["canTrash"];
            if (!canTrash)
            {
                error = "Active Google account does not have permission to move this Drive file to Trash.";
                return false;
            }

            Dictionary<string, object> appProps = GetDict(fileMeta, "appProperties");
            if (appProps == null)
            {
                error = "Drive file is missing TachiMeowmi ownership metadata.";
                return false;
            }

            string role = GetString(appProps, "tachimeowmiRole");
            if (!string.Equals(role, "chapter_cbz", StringComparison.Ordinal))
            {
                error = "Drive file is not a TachiMeowmi chapter backup.";
                return false;
            }

            string propHash = GetString(appProps, "tachimeowmiChapterHash").Trim();
            string expHash = (expectedChapterHash ?? "").Trim();
            if (propHash.Length == 0 || (expHash.Length > 0 && !string.Equals(propHash, expHash, StringComparison.OrdinalIgnoreCase)))
            {
                error = "Drive backup chapter hash does not match the requested chapter.";
                return false;
            }

            string expMangaKey = (expectedMangaKey ?? "").Trim();
            if (expMangaKey.Length > 0)
            {
                string propMangaKey = GetString(appProps, "tachimeowmiMangaKey").Trim();
                string expectedPropKey = ComputeMangaKeyProp(expMangaKey);
                if (!string.Equals(propMangaKey, expectedPropKey, StringComparison.Ordinal))
                {
                    error = "Drive backup manga identity does not match the requested manga.";
                    return false;
                }
            }

            return true;
        }

        private void VerifyActiveAccountForTrash()
        {
            Dictionary<string, object> tokens = BridgeHelper.LoadTokensDict();
            if (tokens == null || !BridgeHelper.HasValidTokens())
            {
                throw new UnauthorizedAccessException("Sign in with Google before trashing a Drive backup.");
            }
            if (!BridgeHelper.HasDriveFileScope())
            {
                throw new UnauthorizedAccessException("Google Drive file access scope is not granted.");
            }

            string expectedEmail = GetString(tokens, "email").Trim();
            string aboutUrl = DriveApiBase + "/about?fields=user(emailAddress)";
            int aboutStatus;
            string aboutBody = DriveRequestText("GET", aboutUrl, true, out aboutStatus);
            if (aboutStatus != 200)
            {
                throw new UnauthorizedAccessException("Could not verify active Google account: " + ExtractGoogleError(aboutBody, aboutStatus));
            }

            Dictionary<string, object> aboutRoot = null;
            try { aboutRoot = serializer.Deserialize<Dictionary<string, object>>(aboutBody); } catch { }
            Dictionary<string, object> user = GetDict(aboutRoot, "user");
            string liveEmail = GetString(user, "emailAddress").Trim();
            if (liveEmail.Length == 0)
            {
                throw new UnauthorizedAccessException("Google Drive did not return an active signed-in account email.");
            }
            if (expectedEmail.Length > 0 && !string.Equals(expectedEmail, liveEmail, StringComparison.OrdinalIgnoreCase))
            {
                throw new UnauthorizedAccessException("Active Google Drive account does not match the signed-in account.");
            }
        }

        public bool TrashChapter(string fileId, string chapterHash, string expectedMangaKey)
        {
            string targetId = (fileId ?? "").Trim();
            string targetHash = (chapterHash ?? "").Trim();
            string targetMangaKey = (expectedMangaKey ?? "").Trim();

            VerifyActiveAccountForTrash();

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

            string metaUrl = DriveApiBase + "/files/" + Uri.EscapeDataString(targetId) +
                "?fields=id,name,trashed,capabilities(canTrash),appProperties";
            int metaStatus;
            string metaBody = DriveRequestText("GET", metaUrl, true, out metaStatus);
            if (metaStatus == 403)
            {
                throw new UnauthorizedAccessException(ExtractGoogleError(metaBody, metaStatus));
            }
            if (metaStatus != 200)
            {
                throw new InvalidOperationException(ExtractGoogleError(metaBody, metaStatus));
            }

            Dictionary<string, object> fileMeta = null;
            try { fileMeta = serializer.Deserialize<Dictionary<string, object>>(metaBody); } catch { }
            string validationError;
            if (!ValidateTrashTargetMetadata(fileMeta, targetHash, targetMangaKey, out validationError))
            {
                if (validationError != null && validationError.IndexOf("permission", StringComparison.OrdinalIgnoreCase) >= 0)
                {
                    throw new UnauthorizedAccessException(validationError);
                }
                throw new InvalidDataException(validationError ?? "Drive file metadata validation failed.");
            }

            // Explicit Trash ONLY — NEVER fall back to HTTP DELETE.
            string patchUrl = DriveApiBase + "/files/" + Uri.EscapeDataString(targetId) + "?fields=id,trashed";
            int patchStatus;
            string patchBody = DriveRequestText("PATCH", patchUrl, "{\"trashed\":true}", "application/json; charset=utf-8", true, out patchStatus);
            if (patchStatus == 403)
            {
                throw new UnauthorizedAccessException(ExtractGoogleError(patchBody, patchStatus));
            }
            if (patchStatus != 200 && patchStatus != 204)
            {
                throw new InvalidOperationException(ExtractGoogleError(patchBody, patchStatus));
            }

            if (!string.IsNullOrWhiteSpace(patchBody))
            {
                try
                {
                    Dictionary<string, object> patchResp = serializer.Deserialize<Dictionary<string, object>>(patchBody);
                    if (patchResp != null && patchResp.ContainsKey("trashed") && patchResp["trashed"] is bool && !(bool)patchResp["trashed"])
                    {
                        throw new InvalidOperationException("Google Drive did not confirm file was moved to Trash.");
                    }
                }
                catch (InvalidOperationException)
                {
                    throw;
                }
                catch { }
            }

            EvictCachedFile(targetId);
            RemoveFromBackupsIndex(targetId, targetHash);
            return true;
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

    class SynopsisService
    {
        private const string UserAgent = "TachiMeowmi-Desktop/1.0";
        private const int HttpTimeoutMs = 10000;

        private static readonly Regex HtmlLineBreakRegex =
            new Regex(@"<\s*(?:br\s*/?|/\s*p|/\s*div)\s*>", RegexOptions.IgnoreCase | RegexOptions.Compiled);
        private static readonly Regex HtmlTagRegex =
            new Regex(@"<[^>]+>", RegexOptions.Compiled);
        private static readonly Regex BbCodeTagRegex =
            new Regex(@"\[/?(?:b|i|u|s|url|img|quote|spoiler|color|size|list|center|code|hr|\*)(?:=[^\]]*)?\]", RegexOptions.IgnoreCase | RegexOptions.Compiled);
        private static readonly Regex MalRewriteRegex =
            new Regex(@"\s*\[Written by MAL Rewrite\]\s*$", RegexOptions.IgnoreCase | RegexOptions.Compiled);
        private static readonly Regex HorizontalSpacesRegex =
            new Regex(@"[ \t]+", RegexOptions.Compiled);
        private static readonly Regex ExcessNewlinesRegex =
            new Regex(@"\n{3,}", RegexOptions.Compiled);
        private static readonly Regex DigitRunRegex =
            new Regex(@"\d+", RegexOptions.Compiled);

        private readonly object storeLock = new object();
        private readonly string storePath;
        private readonly JavaScriptSerializer serializer = new JavaScriptSerializer();

        public SynopsisService()
            : this(BridgeHelper.GetSynopsesPath())
        {
        }

        public SynopsisService(string storePath)
        {
            this.storePath = string.IsNullOrEmpty(storePath) ? BridgeHelper.GetSynopsesPath() : storePath;
            serializer.MaxJsonLength = 8 * 1024 * 1024;
        }

        public static string SanitizeSynopsis(string raw)
        {
            if (string.IsNullOrWhiteSpace(raw)) return "";

            string text = raw.Replace("\r\n", "\n").Replace("\r", "\n");
            text = HtmlLineBreakRegex.Replace(text, "\n");
            text = HtmlTagRegex.Replace(text, "");
            text = WebUtility.HtmlDecode(text);
            text = text.Replace('\u00A0', ' ');
            text = BbCodeTagRegex.Replace(text, "");

            // Strip trailing "[Written by MAL Rewrite]" (repeat in case duplicated)
            for (int i = 0; i < 3; i++)
            {
                string next = MalRewriteRegex.Replace(text, "");
                if (next.Length == text.Length) break;
                text = next;
            }

            string[] lines = text.Split('\n');
            StringBuilder sb = new StringBuilder(text.Length);
            for (int i = 0; i < lines.Length; i++)
            {
                string line = HorizontalSpacesRegex.Replace(lines[i], " ").Trim();
                if (i > 0) sb.Append('\n');
                sb.Append(line);
            }

            string normalized = ExcessNewlinesRegex.Replace(sb.ToString(), "\n\n").Trim();
            return normalized;
        }

        public static string NormalizeTitleForMatch(string title)
        {
            if (string.IsNullOrWhiteSpace(title)) return "";
            string s = title.Replace('\u00D7', 'x')
                            .Replace("'", "")
                            .Replace("\u2019", "")
                            .Replace("\u2018", "")
                            .ToLowerInvariant();
            StringBuilder sb = new StringBuilder(s.Length);
            bool prevSpace = true;
            for (int i = 0; i < s.Length; i++)
            {
                char c = s[i];
                if (char.IsLetterOrDigit(c))
                {
                    sb.Append(c);
                    prevSpace = false;
                }
                else
                {
                    if (!prevSpace)
                    {
                        sb.Append(' ');
                        prevSpace = true;
                    }
                }
            }
            return sb.ToString().Trim();
        }

        private static List<string> ExtractDigitTokens(string normalized)
        {
            List<string> digits = new List<string>();
            if (string.IsNullOrEmpty(normalized)) return digits;
            MatchCollection matches = DigitRunRegex.Matches(normalized);
            for (int i = 0; i < matches.Count; i++)
            {
                digits.Add(matches[i].Value);
            }
            return digits;
        }

        private static int LevenshteinDistance(string a, string b)
        {
            int n = a.Length;
            int m = b.Length;
            if (n == 0) return m;
            if (m == 0) return n;

            int[] prev = new int[m + 1];
            int[] curr = new int[m + 1];
            for (int j = 0; j <= m; j++) prev[j] = j;

            for (int i = 1; i <= n; i++)
            {
                curr[0] = i;
                char ca = a[i - 1];
                for (int j = 1; j <= m; j++)
                {
                    int cost = (ca == b[j - 1]) ? 0 : 1;
                    int del = prev[j] + 1;
                    int ins = curr[j - 1] + 1;
                    int sub = prev[j - 1] + cost;
                    int best = del < ins ? del : ins;
                    if (sub < best) best = sub;
                    curr[j] = best;
                }
                int[] swap = prev;
                prev = curr;
                curr = swap;
            }
            return prev[m];
        }

        public static bool IsStrictTitleMatch(string queryTitle, string candidateTitle, out double score)
        {
            score = 0.0;
            string na = NormalizeTitleForMatch(queryTitle);
            string nb = NormalizeTitleForMatch(candidateTitle);
            if (na.Length == 0 || nb.Length == 0)
            {
                return false;
            }
            if (string.Equals(na, nb, StringComparison.Ordinal))
            {
                score = 1.0;
                return true;
            }

            string compactA = na.Replace(" ", "");
            string compactB = nb.Replace(" ", "");
            if (compactA.Length > 0 && string.Equals(compactA, compactB, StringComparison.Ordinal))
            {
                score = 0.98;
                return true;
            }

            int maxLen = Math.Max(na.Length, nb.Length);
            double levSim = 1.0 - ((double)LevenshteinDistance(na, nb) / (double)maxLen);

            List<string> digitsA = ExtractDigitTokens(na);
            List<string> digitsB = ExtractDigitTokens(nb);
            if (digitsA.Count != digitsB.Count)
            {
                score = Math.Max(0.0, 0.4 * levSim);
                return false;
            }
            for (int i = 0; i < digitsA.Count; i++)
            {
                if (!string.Equals(digitsA[i], digitsB[i], StringComparison.Ordinal))
                {
                    score = Math.Max(0.0, 0.4 * levSim);
                    return false;
                }
            }

            string[] tokensA = na.Split(new char[] { ' ' }, StringSplitOptions.RemoveEmptyEntries);
            string[] tokensB = nb.Split(new char[] { ' ' }, StringSplitOptions.RemoveEmptyEntries);
            Dictionary<string, int> countsB = new Dictionary<string, int>(StringComparer.Ordinal);
            for (int i = 0; i < tokensB.Length; i++)
            {
                int c;
                countsB[tokensB[i]] = countsB.TryGetValue(tokensB[i], out c) ? (c + 1) : 1;
            }
            int common = 0;
            for (int i = 0; i < tokensA.Length; i++)
            {
                int c;
                if (countsB.TryGetValue(tokensA[i], out c) && c > 0)
                {
                    common++;
                    countsB[tokensA[i]] = c - 1;
                }
            }
            double dice = (tokensA.Length + tokensB.Length) > 0
                ? (2.0 * common) / (double)(tokensA.Length + tokensB.Length)
                : 0.0;

            score = (0.5 * levSim) + (0.5 * dice);
            if ((levSim >= 0.85 && dice >= 0.80) || (levSim >= 0.90 && tokensA.Length == tokensB.Length))
            {
                return true;
            }
            return false;
        }

        private class LookupCandidate
        {
            public bool Found;
            public string Synopsis;
            public string Source;
            public string MatchedTitle;
            public string SourceUrl;
        }

        public Dictionary<string, object> Lookup(string title, int malId, long muId)
        {
            string cleanTitle = (title ?? "").Trim();
            if (muId <= 0 && malId <= 0 && cleanTitle.Length == 0)
            {
                Dictionary<string, object> err = new Dictionary<string, object>();
                err["ok"] = false;
                err["error"] = "Expected 'title', 'malId', or 'muId'.";
                return err;
            }

            int cleanSuccesses = 0;
            string lastError = "";
            LookupCandidate hit = null;

            // (a) Direct MangaUpdates ID lookup
            if (muId > 0)
            {
                string stepErr;
                hit = FetchMangaUpdatesById(muId, out stepErr);
                if (string.IsNullOrEmpty(stepErr)) cleanSuccesses++;
                else lastError = stepErr;
                if (hit != null && hit.Found)
                {
                    return BuildLookupSuccess(hit);
                }
            }

            // (b) Direct MyAnimeList (Jikan) ID lookup
            if (malId > 0)
            {
                string stepErr;
                hit = FetchJikanById(malId, out stepErr);
                if (string.IsNullOrEmpty(stepErr)) cleanSuccesses++;
                else lastError = stepErr;
                if (hit != null && hit.Found)
                {
                    return BuildLookupSuccess(hit);
                }
            }

            // (c) Fallback title search: MangaUpdates first, then Jikan
            if (cleanTitle.Length > 0)
            {
                string muErr;
                hit = SearchMangaUpdates(cleanTitle, out muErr);
                if (string.IsNullOrEmpty(muErr)) cleanSuccesses++;
                else lastError = muErr;
                if (hit != null && hit.Found)
                {
                    return BuildLookupSuccess(hit);
                }

                string jikanErr;
                hit = SearchJikan(cleanTitle, out jikanErr);
                if (string.IsNullOrEmpty(jikanErr)) cleanSuccesses++;
                else lastError = jikanErr;
                if (hit != null && hit.Found)
                {
                    return BuildLookupSuccess(hit);
                }
            }

            if (cleanSuccesses == 0 && !string.IsNullOrEmpty(lastError))
            {
                Dictionary<string, object> err = new Dictionary<string, object>();
                err["ok"] = false;
                err["error"] = lastError;
                return err;
            }

            Dictionary<string, object> notFound = new Dictionary<string, object>();
            notFound["ok"] = true;
            notFound["found"] = false;
            notFound["synopsis"] = "";
            notFound["source"] = "";
            notFound["matchedTitle"] = "";
            notFound["sourceUrl"] = "";
            return notFound;
        }

        private static Dictionary<string, object> BuildLookupSuccess(LookupCandidate hit)
        {
            Dictionary<string, object> payload = new Dictionary<string, object>();
            payload["ok"] = true;
            payload["found"] = true;
            payload["synopsis"] = hit.Synopsis ?? "";
            payload["source"] = hit.Source ?? "";
            payload["matchedTitle"] = hit.MatchedTitle ?? "";
            payload["sourceUrl"] = hit.SourceUrl ?? "";
            return payload;
        }

        private LookupCandidate FetchMangaUpdatesById(long muId, out string error)
        {
            error = null;
            try
            {
                string url = "https://api.mangaupdates.com/v1/series/" + muId.ToString(CultureInfo.InvariantCulture);
                Dictionary<string, object> data = HttpGetJson(url);
                if (data == null) return null;

                string synopsis = SanitizeSynopsis(GetDictString(data, "description"));
                if (synopsis.Length == 0) return null;

                LookupCandidate cand = new LookupCandidate();
                cand.Found = true;
                cand.Synopsis = synopsis;
                cand.Source = "MangaUpdates";
                cand.MatchedTitle = WebUtility.HtmlDecode(GetDictString(data, "title"));
                cand.SourceUrl = GetDictString(data, "url");
                if (string.IsNullOrEmpty(cand.SourceUrl))
                {
                    cand.SourceUrl = "https://www.mangaupdates.com/series.html?id=" + muId.ToString(CultureInfo.InvariantCulture);
                }
                return cand;
            }
            catch (WebException ex)
            {
                HttpWebResponse hresp = ex.Response as HttpWebResponse;
                if (hresp != null && hresp.StatusCode == HttpStatusCode.NotFound)
                {
                    return null;
                }
                error = "MangaUpdates lookup failed: " + ex.Message;
                return null;
            }
            catch (Exception ex)
            {
                error = "MangaUpdates lookup failed: " + ex.Message;
                return null;
            }
        }

        private LookupCandidate FetchJikanById(int malId, out string error)
        {
            error = null;
            try
            {
                string url = "https://api.jikan.moe/v4/manga/" + malId.ToString(CultureInfo.InvariantCulture);
                Dictionary<string, object> root = HttpGetJson(url);
                Dictionary<string, object> data = root != null && root.ContainsKey("data")
                    ? root["data"] as Dictionary<string, object> : null;
                if (data == null) return null;

                string synopsis = SanitizeSynopsis(GetDictString(data, "synopsis"));
                if (synopsis.Length == 0) return null;

                LookupCandidate cand = new LookupCandidate();
                cand.Found = true;
                cand.Synopsis = synopsis;
                cand.Source = "MyAnimeList";
                cand.MatchedTitle = GetDictString(data, "title");
                cand.SourceUrl = GetDictString(data, "url");
                if (string.IsNullOrEmpty(cand.SourceUrl))
                {
                    cand.SourceUrl = "https://myanimelist.net/manga/" + malId.ToString(CultureInfo.InvariantCulture);
                }
                return cand;
            }
            catch (WebException ex)
            {
                HttpWebResponse hresp = ex.Response as HttpWebResponse;
                if (hresp != null && hresp.StatusCode == HttpStatusCode.NotFound)
                {
                    return null;
                }
                error = "MyAnimeList lookup failed: " + ex.Message;
                return null;
            }
            catch (Exception ex)
            {
                error = "MyAnimeList lookup failed: " + ex.Message;
                return null;
            }
        }

        private LookupCandidate SearchMangaUpdates(string title, out string error)
        {
            error = null;
            try
            {
                Dictionary<string, object> reqBody = new Dictionary<string, object>();
                reqBody["search"] = title;
                reqBody["perpage"] = 5;
                Dictionary<string, object> root = HttpPostJson("https://api.mangaupdates.com/v1/series/search", reqBody);
                if (root == null || !root.ContainsKey("results") || !(root["results"] is System.Collections.IEnumerable))
                {
                    return null;
                }

                double bestScore = -1.0;
                Dictionary<string, object> bestRecord = null;
                string bestMatchedTitle = "";

                foreach (object itemObj in (System.Collections.IEnumerable)root["results"])
                {
                    Dictionary<string, object> item = itemObj as Dictionary<string, object>;
                    if (item == null) continue;
                    Dictionary<string, object> rec = item.ContainsKey("record")
                        ? item["record"] as Dictionary<string, object> : null;
                    if (rec == null) continue;

                    List<string> candidateTitles = new List<string>();
                    string recTitle = WebUtility.HtmlDecode(GetDictString(rec, "title"));
                    string hitTitle = WebUtility.HtmlDecode(GetDictString(item, "hit_title"));
                    if (!string.IsNullOrWhiteSpace(recTitle)) candidateTitles.Add(recTitle);
                    if (!string.IsNullOrWhiteSpace(hitTitle)) candidateTitles.Add(hitTitle);

                    for (int i = 0; i < candidateTitles.Count; i++)
                    {
                        double score;
                        if (IsStrictTitleMatch(title, candidateTitles[i], out score) && score > bestScore)
                        {
                            bestScore = score;
                            bestRecord = rec;
                            bestMatchedTitle = !string.IsNullOrWhiteSpace(recTitle) ? recTitle : candidateTitles[i];
                        }
                    }
                }

                if (bestRecord == null) return null;

                string synopsis = SanitizeSynopsis(GetDictString(bestRecord, "description"));
                string sourceUrl = GetDictString(bestRecord, "url");
                long seriesId = GetDictLong(bestRecord, "series_id", 0);

                // If search snippet is empty or truncated with ellipsis, try full series detail endpoint
                if ((synopsis.Length == 0 || synopsis.EndsWith("...", StringComparison.Ordinal)) && seriesId > 0)
                {
                    string detailErr;
                    LookupCandidate full = FetchMangaUpdatesById(seriesId, out detailErr);
                    if (full != null && full.Found && full.Synopsis.Length >= synopsis.Length)
                    {
                        return full;
                    }
                }

                if (synopsis.Length == 0) return null;

                LookupCandidate cand = new LookupCandidate();
                cand.Found = true;
                cand.Synopsis = synopsis;
                cand.Source = "MangaUpdates";
                cand.MatchedTitle = bestMatchedTitle;
                cand.SourceUrl = sourceUrl;
                return cand;
            }
            catch (Exception ex)
            {
                error = "MangaUpdates search failed: " + ex.Message;
                return null;
            }
        }

        private LookupCandidate SearchJikan(string title, out string error)
        {
            error = null;
            try
            {
                string url = "https://api.jikan.moe/v4/manga?q=" + Uri.EscapeDataString(title) + "&limit=5";
                Dictionary<string, object> root = HttpGetJson(url);
                if (root == null || !root.ContainsKey("data") || !(root["data"] is System.Collections.IEnumerable))
                {
                    return null;
                }

                double bestScore = -1.0;
                LookupCandidate bestCandidate = null;

                foreach (object itemObj in (System.Collections.IEnumerable)root["data"])
                {
                    Dictionary<string, object> item = itemObj as Dictionary<string, object>;
                    if (item == null) continue;

                    string synopsis = SanitizeSynopsis(GetDictString(item, "synopsis"));
                    if (synopsis.Length == 0) continue;

                    List<string> titles = new List<string>();
                    AddIfNonEmpty(titles, GetDictString(item, "title"));
                    AddIfNonEmpty(titles, GetDictString(item, "title_english"));
                    AddIfNonEmpty(titles, GetDictString(item, "title_japanese"));
                    if (item.ContainsKey("title_synonyms") && item["title_synonyms"] is System.Collections.IEnumerable)
                    {
                        foreach (object syn in (System.Collections.IEnumerable)item["title_synonyms"])
                        {
                            AddIfNonEmpty(titles, syn != null ? Convert.ToString(syn) : "");
                        }
                    }
                    if (item.ContainsKey("titles") && item["titles"] is System.Collections.IEnumerable)
                    {
                        foreach (object tObj in (System.Collections.IEnumerable)item["titles"])
                        {
                            Dictionary<string, object> tDict = tObj as Dictionary<string, object>;
                            if (tDict != null)
                            {
                                AddIfNonEmpty(titles, GetDictString(tDict, "title"));
                            }
                        }
                    }

                    double itemBest = -1.0;
                    for (int i = 0; i < titles.Count; i++)
                    {
                        double score;
                        if (IsStrictTitleMatch(title, titles[i], out score) && score > itemBest)
                        {
                            itemBest = score;
                        }
                    }

                    if (itemBest > bestScore)
                    {
                        bestScore = itemBest;
                        bestCandidate = new LookupCandidate();
                        bestCandidate.Found = true;
                        bestCandidate.Synopsis = synopsis;
                        bestCandidate.Source = "MyAnimeList";
                        bestCandidate.MatchedTitle = GetDictString(item, "title");
                        bestCandidate.SourceUrl = GetDictString(item, "url");
                    }
                }

                return bestCandidate;
            }
            catch (Exception ex)
            {
                error = "MyAnimeList search failed: " + ex.Message;
                return null;
            }
        }

        private static void AddIfNonEmpty(List<string> list, string val)
        {
            if (!string.IsNullOrWhiteSpace(val))
            {
                list.Add(val.Trim());
            }
        }

        private Dictionary<string, object> HttpGetJson(string url)
        {
            HttpWebRequest req = (HttpWebRequest)WebRequest.Create(url);
            req.Method = "GET";
            req.UserAgent = UserAgent;
            req.Accept = "application/json";
            req.Timeout = HttpTimeoutMs;
            req.ReadWriteTimeout = HttpTimeoutMs;
            using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
            using (StreamReader sr = new StreamReader(resp.GetResponseStream(), Encoding.UTF8))
            {
                string raw = sr.ReadToEnd();
                if (string.IsNullOrWhiteSpace(raw)) return null;
                return serializer.Deserialize<Dictionary<string, object>>(raw);
            }
        }

        private Dictionary<string, object> HttpPostJson(string url, object bodyObj)
        {
            HttpWebRequest req = (HttpWebRequest)WebRequest.Create(url);
            req.Method = "POST";
            req.UserAgent = UserAgent;
            req.Accept = "application/json";
            req.ContentType = "application/json; charset=utf-8";
            req.Timeout = HttpTimeoutMs;
            req.ReadWriteTimeout = HttpTimeoutMs;
            byte[] payload = Encoding.UTF8.GetBytes(serializer.Serialize(bodyObj));
            req.ContentLength = payload.Length;
            using (Stream reqStream = req.GetRequestStream())
            {
                reqStream.Write(payload, 0, payload.Length);
            }
            using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
            using (StreamReader sr = new StreamReader(resp.GetResponseStream(), Encoding.UTF8))
            {
                string raw = sr.ReadToEnd();
                if (string.IsNullOrWhiteSpace(raw)) return null;
                return serializer.Deserialize<Dictionary<string, object>>(raw);
            }
        }

        public Dictionary<string, object> GetSaved(string mangaKey)
        {
            string key = (mangaKey ?? "").Trim();
            Dictionary<string, object> result = new Dictionary<string, object>();
            result["ok"] = true;
            result["found"] = false;
            result["synopsis"] = "";
            result["source"] = "";
            result["updatedAt"] = "";

            if (key.Length == 0) return result;

            lock (storeLock)
            {
                Dictionary<string, object> all = LoadStoreLocked();
                if (all.ContainsKey(key) && all[key] is Dictionary<string, object>)
                {
                    Dictionary<string, object> entry = (Dictionary<string, object>)all[key];
                    result["found"] = true;
                    result["synopsis"] = GetDictString(entry, "synopsis");
                    result["source"] = GetDictString(entry, "source");
                    result["updatedAt"] = GetDictString(entry, "updatedAt");
                }
            }
            return result;
        }

        public void Save(string mangaKey, string synopsis, string source)
        {
            string key = (mangaKey ?? "").Trim();
            if (key.Length == 0)
            {
                throw new ArgumentException("Expected non-empty 'mangaKey'.");
            }

            lock (storeLock)
            {
                Dictionary<string, object> all = LoadStoreLocked();
                Dictionary<string, object> entry = new Dictionary<string, object>();
                entry["synopsis"] = synopsis ?? "";
                entry["source"] = source ?? "";
                entry["updatedAt"] = DateTime.UtcNow.ToString("yyyy-MM-ddTHH:mm:ssZ");
                all[key] = entry;
                BridgeHelper.AtomicWriteText(storePath, serializer.Serialize(all));
            }
        }

        private Dictionary<string, object> LoadStoreLocked()
        {
            if (!File.Exists(storePath))
            {
                return new Dictionary<string, object>(StringComparer.Ordinal);
            }
            try
            {
                string raw = File.ReadAllText(storePath, Encoding.UTF8);
                if (string.IsNullOrWhiteSpace(raw))
                {
                    return new Dictionary<string, object>(StringComparer.Ordinal);
                }
                Dictionary<string, object> loaded = serializer.Deserialize<Dictionary<string, object>>(raw);
                return loaded ?? new Dictionary<string, object>(StringComparer.Ordinal);
            }
            catch
            {
                return new Dictionary<string, object>(StringComparer.Ordinal);
            }
        }

        private static string GetDictString(Dictionary<string, object> dict, string key)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return "";
            return Convert.ToString(dict[key]) ?? "";
        }

        private static long GetDictLong(Dictionary<string, object> dict, string key, long defaultValue)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return defaultValue;
            object val = dict[key];
            try
            {
                if (val is long) return (long)val;
                if (val is int) return (int)val;
                if (val is double) return (long)Math.Round((double)val);
                long parsed;
                if (long.TryParse(Convert.ToString(val, CultureInfo.InvariantCulture), NumberStyles.Integer, CultureInfo.InvariantCulture, out parsed))
                {
                    return parsed;
                }
            }
            catch { }
            return defaultValue;
        }
    }

    delegate string TagHttpTransport(string method, string url, string jsonBody);

    class TagLookupService
    {
        private const string UserAgent = "TachiMeowmi-Desktop/1.0";
        private const int HttpTimeoutMs = 15000;

        public const int MaxTags = 24;
        public const int RichTagThreshold = 5;
        public const int AniListMinTagRank = 55;
        public const int MangaUpdatesMinVotes = 3;
        public const int MangaUpdatesMaxCategories = 12;

        private const string AniListEndpoint = "https://graphql.anilist.co";
        private const string AniListByIdQuery =
            "query ($id: Int) { Media(id: $id, type: MANGA) { id title { romaji english native } synonyms genres tags { name rank isMediaSpoiler isGeneralSpoiler } } }";
        private const string AniListSearchQuery =
            "query ($search: String) { Page(page: 1, perPage: 5) { media(search: $search, type: MANGA) { id title { romaji english native } synonyms genres tags { name rank isMediaSpoiler isGeneralSpoiler } } } }";

        private static readonly object HostRateLock = new object();
        private static readonly Dictionary<string, DateTime> NextAllowedUtcByHost =
            new Dictionary<string, DateTime>(StringComparer.OrdinalIgnoreCase);

        private readonly TagHttpTransport transport;
        private readonly bool skipRateLimit;
        private readonly JavaScriptSerializer serializer = new JavaScriptSerializer();

        public TagLookupService()
            : this(null, false)
        {
        }

        public TagLookupService(TagHttpTransport transport, bool skipRateLimit)
        {
            this.transport = transport;
            this.skipRateLimit = skipRateLimit;
            this.serializer.MaxJsonLength = 8 * 1024 * 1024;
        }

        private class TagHit
        {
            public List<string> Tags = new List<string>();
            public string Source = "";
            public string MatchedTitle = "";
        }

        private class RankedTag
        {
            public string Name;
            public int Score;
            public int Index;
        }

        public static List<string> NormalizeTags(IEnumerable<string> rawTags, int maxCount)
        {
            List<string> result = new List<string>();
            if (rawTags == null || maxCount <= 0) return result;
            HashSet<string> seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (string raw in rawTags)
            {
                if (raw == null) continue;
                string cleaned = raw.Trim();
                if (cleaned.Length == 0) continue;
                if (cleaned.IndexOf('\r') >= 0 || cleaned.IndexOf('\n') >= 0 || cleaned.IndexOf('\t') >= 0)
                {
                    cleaned = Regex.Replace(cleaned, @"\s+", " ").Trim();
                }
                if (cleaned.Length == 0) continue;
                if (seen.Add(cleaned))
                {
                    result.Add(cleaned);
                    if (result.Count >= maxCount) break;
                }
            }
            return result;
        }

        public static List<string> ExtractAniListTags(Dictionary<string, object> media)
        {
            List<string> combined = new List<string>();
            if (media == null) return combined;

            object genresObj;
            if (media.TryGetValue("genres", out genresObj) && genresObj is System.Collections.IEnumerable &&
                !(genresObj is string) && !(genresObj is Dictionary<string, object>))
            {
                foreach (object g in (System.Collections.IEnumerable)genresObj)
                {
                    string gs = g as string;
                    if (!string.IsNullOrWhiteSpace(gs)) combined.Add(gs.Trim());
                }
            }

            List<RankedTag> ranked = new List<RankedTag>();
            object tagsObj;
            if (media.TryGetValue("tags", out tagsObj) && tagsObj is System.Collections.IEnumerable &&
                !(tagsObj is string) && !(tagsObj is Dictionary<string, object>))
            {
                int idx = 0;
                foreach (object tObj in (System.Collections.IEnumerable)tagsObj)
                {
                    Dictionary<string, object> tag = tObj as Dictionary<string, object>;
                    if (tag == null) continue;
                    if (GetDictBool(tag, "isMediaSpoiler") || GetDictBool(tag, "isGeneralSpoiler")) continue;
                    int rank = GetDictInt(tag, "rank", 0);
                    if (rank < AniListMinTagRank) continue;
                    string name = GetDictString(tag, "name").Trim();
                    if (name.Length == 0) continue;
                    RankedTag rt = new RankedTag();
                    rt.Name = name;
                    rt.Score = rank;
                    rt.Index = idx++;
                    ranked.Add(rt);
                }
            }

            ranked.Sort(delegate(RankedTag a, RankedTag b)
            {
                int cmp = b.Score.CompareTo(a.Score);
                return cmp != 0 ? cmp : a.Index.CompareTo(b.Index);
            });
            for (int i = 0; i < ranked.Count; i++)
            {
                combined.Add(ranked[i].Name);
            }

            return NormalizeTags(combined, int.MaxValue);
        }

        public static List<string> ExtractMangaUpdatesTags(Dictionary<string, object> record)
        {
            List<string> combined = new List<string>();
            if (record == null) return combined;

            object genresObj;
            if (record.TryGetValue("genres", out genresObj) && genresObj is System.Collections.IEnumerable &&
                !(genresObj is string) && !(genresObj is Dictionary<string, object>))
            {
                foreach (object gObj in (System.Collections.IEnumerable)genresObj)
                {
                    Dictionary<string, object> gDict = gObj as Dictionary<string, object>;
                    if (gDict == null) continue;
                    string name = WebUtility.HtmlDecode(GetDictString(gDict, "genre")).Trim();
                    if (name.Length > 0) combined.Add(name);
                }
            }

            List<RankedTag> ranked = new List<RankedTag>();
            object catsObj;
            if (record.TryGetValue("categories", out catsObj) && catsObj is System.Collections.IEnumerable &&
                !(catsObj is string) && !(catsObj is Dictionary<string, object>))
            {
                int idx = 0;
                foreach (object cObj in (System.Collections.IEnumerable)catsObj)
                {
                    Dictionary<string, object> cDict = cObj as Dictionary<string, object>;
                    if (cDict == null) continue;
                    int votes = GetDictInt(cDict, "votes", 0);
                    if (votes < MangaUpdatesMinVotes) continue;
                    string name = WebUtility.HtmlDecode(GetDictString(cDict, "category")).Trim();
                    if (name.Length == 0) continue;
                    RankedTag rt = new RankedTag();
                    rt.Name = name;
                    rt.Score = votes;
                    rt.Index = idx++;
                    ranked.Add(rt);
                }
            }

            ranked.Sort(delegate(RankedTag a, RankedTag b)
            {
                int cmp = b.Score.CompareTo(a.Score);
                return cmp != 0 ? cmp : a.Index.CompareTo(b.Index);
            });
            int take = Math.Min(MangaUpdatesMaxCategories, ranked.Count);
            for (int i = 0; i < take; i++)
            {
                combined.Add(ranked[i].Name);
            }

            return NormalizeTags(combined, int.MaxValue);
        }

        public static List<string> ExtractJikanTags(Dictionary<string, object> data)
        {
            List<string> combined = new List<string>();
            if (data == null) return combined;
            string[] fields = new string[] { "genres", "themes", "demographics" };
            for (int f = 0; f < fields.Length; f++)
            {
                object listObj;
                if (!data.TryGetValue(fields[f], out listObj) || !(listObj is System.Collections.IEnumerable) ||
                    listObj is string || listObj is Dictionary<string, object>)
                {
                    continue;
                }
                foreach (object itemObj in (System.Collections.IEnumerable)listObj)
                {
                    Dictionary<string, object> item = itemObj as Dictionary<string, object>;
                    if (item == null) continue;
                    string name = GetDictString(item, "name").Trim();
                    if (name.Length > 0) combined.Add(name);
                }
            }
            return NormalizeTags(combined, int.MaxValue);
        }

        private static string ExtractAniListMatchedTitle(Dictionary<string, object> media)
        {
            if (media == null || !media.ContainsKey("title")) return "";
            Dictionary<string, object> t = media["title"] as Dictionary<string, object>;
            if (t == null) return "";
            string en = GetDictString(t, "english").Trim();
            if (en.Length > 0) return en;
            string ro = GetDictString(t, "romaji").Trim();
            if (ro.Length > 0) return ro;
            return GetDictString(t, "native").Trim();
        }

        private static List<string> GetAniListCandidateTitles(Dictionary<string, object> media)
        {
            List<string> titles = new List<string>();
            if (media == null) return titles;
            object titleObj;
            if (media.TryGetValue("title", out titleObj) && titleObj is Dictionary<string, object>)
            {
                Dictionary<string, object> t = (Dictionary<string, object>)titleObj;
                AddIfNonEmpty(titles, GetDictString(t, "english"));
                AddIfNonEmpty(titles, GetDictString(t, "romaji"));
                AddIfNonEmpty(titles, GetDictString(t, "native"));
            }
            object synObj;
            if (media.TryGetValue("synonyms", out synObj) && synObj is System.Collections.IEnumerable &&
                !(synObj is string) && !(synObj is Dictionary<string, object>))
            {
                foreach (object s in (System.Collections.IEnumerable)synObj)
                {
                    AddIfNonEmpty(titles, s != null ? Convert.ToString(s) : "");
                }
            }
            return titles;
        }

        public Dictionary<string, object> Lookup(string title, int anilistId, int malId, long muId)
        {
            string cleanTitle = (title ?? "").Trim();
            if (anilistId <= 0 && malId <= 0 && muId <= 0 && cleanTitle.Length == 0)
            {
                Dictionary<string, object> bad = new Dictionary<string, object>();
                bad["ok"] = false;
                bad["error"] = "Expected 'title', 'anilistId', 'malId', or 'muId'.";
                return bad;
            }

            int cleanSuccesses = 0;
            string lastError = "";
            List<string> rawMerged = new List<string>();
            List<string> sources = new List<string>();
            string matchedTitle = "";

            // Phase 1: directly-linked IDs first (AniList -> MangaUpdates -> MyAnimeList)
            if (anilistId > 0)
            {
                string stepErr;
                TagHit hit = FetchAniListById(anilistId, out stepErr);
                if (string.IsNullOrEmpty(stepErr)) cleanSuccesses++;
                else lastError = stepErr;
                MergeHit(hit, rawMerged, sources, ref matchedTitle);
            }
            if (muId > 0)
            {
                string stepErr;
                TagHit hit = FetchMangaUpdatesById(muId, out stepErr);
                if (string.IsNullOrEmpty(stepErr)) cleanSuccesses++;
                else lastError = stepErr;
                MergeHit(hit, rawMerged, sources, ref matchedTitle);
            }
            if (malId > 0)
            {
                string stepErr;
                TagHit hit = FetchJikanById(malId, out stepErr);
                if (string.IsNullOrEmpty(stepErr)) cleanSuccesses++;
                else lastError = stepErr;
                MergeHit(hit, rawMerged, sources, ref matchedTitle);
            }

            List<string> mergedTags = NormalizeTags(rawMerged, MaxTags);

            // Phase 2: fallback title search in order AniList -> MangaUpdates -> Jikan
            if (mergedTags.Count == 0 && cleanTitle.Length > 0)
            {
                string stepErr;
                TagHit hit = SearchAniList(cleanTitle, out stepErr);
                if (string.IsNullOrEmpty(stepErr)) cleanSuccesses++;
                else lastError = stepErr;
                MergeHit(hit, rawMerged, sources, ref matchedTitle);
                mergedTags = NormalizeTags(rawMerged, MaxTags);

                if (mergedTags.Count < RichTagThreshold)
                {
                    hit = SearchMangaUpdates(cleanTitle, out stepErr);
                    if (string.IsNullOrEmpty(stepErr)) cleanSuccesses++;
                    else lastError = stepErr;
                    MergeHit(hit, rawMerged, sources, ref matchedTitle);
                    mergedTags = NormalizeTags(rawMerged, MaxTags);
                }

                if (mergedTags.Count < RichTagThreshold)
                {
                    hit = SearchJikan(cleanTitle, out stepErr);
                    if (string.IsNullOrEmpty(stepErr)) cleanSuccesses++;
                    else lastError = stepErr;
                    MergeHit(hit, rawMerged, sources, ref matchedTitle);
                    mergedTags = NormalizeTags(rawMerged, MaxTags);
                }
            }

            if (mergedTags.Count == 0 && cleanSuccesses == 0 && !string.IsNullOrEmpty(lastError))
            {
                Dictionary<string, object> err = new Dictionary<string, object>();
                err["ok"] = false;
                err["error"] = lastError;
                return err;
            }

            List<object> tagList = new List<object>(mergedTags.Count);
            for (int i = 0; i < mergedTags.Count; i++) tagList.Add(mergedTags[i]);
            List<object> sourceList = new List<object>(sources.Count);
            for (int i = 0; i < sources.Count; i++) sourceList.Add(sources[i]);

            Dictionary<string, object> result = new Dictionary<string, object>();
            result["ok"] = true;
            result["found"] = mergedTags.Count > 0;
            result["tags"] = tagList;
            result["sources"] = sourceList;
            result["matchedTitle"] = mergedTags.Count > 0 ? matchedTitle : "";
            return result;
        }

        private static void MergeHit(TagHit hit, List<string> rawMerged, List<string> sources, ref string matchedTitle)
        {
            if (hit == null || hit.Tags == null || hit.Tags.Count == 0) return;
            for (int i = 0; i < hit.Tags.Count; i++) rawMerged.Add(hit.Tags[i]);
            if (!string.IsNullOrEmpty(hit.Source) && !sources.Contains(hit.Source))
            {
                sources.Add(hit.Source);
            }
            if (matchedTitle.Length == 0 && !string.IsNullOrWhiteSpace(hit.MatchedTitle))
            {
                matchedTitle = hit.MatchedTitle.Trim();
            }
        }

        private TagHit FetchAniListById(int anilistId, out string error)
        {
            error = null;
            try
            {
                Dictionary<string, object> vars = new Dictionary<string, object>();
                vars["id"] = anilistId;
                Dictionary<string, object> reqBody = new Dictionary<string, object>();
                reqBody["query"] = AniListByIdQuery;
                reqBody["variables"] = vars;

                Dictionary<string, object> root = HttpPostJson(AniListEndpoint, reqBody);
                Dictionary<string, object> data = root != null && root.ContainsKey("data")
                    ? root["data"] as Dictionary<string, object> : null;
                Dictionary<string, object> media = data != null && data.ContainsKey("Media")
                    ? data["Media"] as Dictionary<string, object> : null;
                if (media == null) return null;

                List<string> tags = ExtractAniListTags(media);
                if (tags.Count == 0) return null;

                TagHit hit = new TagHit();
                hit.Tags = tags;
                hit.Source = "AniList";
                hit.MatchedTitle = ExtractAniListMatchedTitle(media);
                return hit;
            }
            catch (WebException ex)
            {
                HttpWebResponse hresp = ex.Response as HttpWebResponse;
                if (hresp != null && hresp.StatusCode == HttpStatusCode.NotFound) return null;
                error = "AniList tag lookup failed: " + ex.Message;
                return null;
            }
            catch (Exception ex)
            {
                error = "AniList tag lookup failed: " + ex.Message;
                return null;
            }
        }

        private TagHit SearchAniList(string title, out string error)
        {
            error = null;
            try
            {
                Dictionary<string, object> vars = new Dictionary<string, object>();
                vars["search"] = title;
                Dictionary<string, object> reqBody = new Dictionary<string, object>();
                reqBody["query"] = AniListSearchQuery;
                reqBody["variables"] = vars;

                Dictionary<string, object> root = HttpPostJson(AniListEndpoint, reqBody);
                Dictionary<string, object> data = root != null && root.ContainsKey("data")
                    ? root["data"] as Dictionary<string, object> : null;
                Dictionary<string, object> page = data != null && data.ContainsKey("Page")
                    ? data["Page"] as Dictionary<string, object> : null;
                if (page == null || !page.ContainsKey("media") || !(page["media"] is System.Collections.IEnumerable))
                {
                    return null;
                }

                double bestScore = -1.0;
                TagHit bestHit = null;

                foreach (object itemObj in (System.Collections.IEnumerable)page["media"])
                {
                    Dictionary<string, object> media = itemObj as Dictionary<string, object>;
                    if (media == null) continue;
                    List<string> tags = ExtractAniListTags(media);
                    if (tags.Count == 0) continue;

                    List<string> candidates = GetAniListCandidateTitles(media);
                    double itemBest = -1.0;
                    for (int i = 0; i < candidates.Count; i++)
                    {
                        double score;
                        if (SynopsisService.IsStrictTitleMatch(title, candidates[i], out score) && score > itemBest)
                        {
                            itemBest = score;
                        }
                    }

                    if (itemBest > bestScore)
                    {
                        bestScore = itemBest;
                        bestHit = new TagHit();
                        bestHit.Tags = tags;
                        bestHit.Source = "AniList";
                        bestHit.MatchedTitle = ExtractAniListMatchedTitle(media);
                    }
                }

                return bestHit;
            }
            catch (Exception ex)
            {
                error = "AniList tag search failed: " + ex.Message;
                return null;
            }
        }

        private TagHit FetchMangaUpdatesById(long muId, out string error)
        {
            error = null;
            try
            {
                string url = "https://api.mangaupdates.com/v1/series/" + muId.ToString(CultureInfo.InvariantCulture);
                Dictionary<string, object> data = HttpGetJson(url);
                if (data == null) return null;

                List<string> tags = ExtractMangaUpdatesTags(data);
                if (tags.Count == 0) return null;

                TagHit hit = new TagHit();
                hit.Tags = tags;
                hit.Source = "MangaUpdates";
                hit.MatchedTitle = WebUtility.HtmlDecode(GetDictString(data, "title"));
                return hit;
            }
            catch (WebException ex)
            {
                HttpWebResponse hresp = ex.Response as HttpWebResponse;
                if (hresp != null && hresp.StatusCode == HttpStatusCode.NotFound) return null;
                error = "MangaUpdates tag lookup failed: " + ex.Message;
                return null;
            }
            catch (Exception ex)
            {
                error = "MangaUpdates tag lookup failed: " + ex.Message;
                return null;
            }
        }

        private TagHit SearchMangaUpdates(string title, out string error)
        {
            error = null;
            try
            {
                Dictionary<string, object> reqBody = new Dictionary<string, object>();
                reqBody["search"] = title;
                reqBody["perpage"] = 5;
                Dictionary<string, object> root = HttpPostJson("https://api.mangaupdates.com/v1/series/search", reqBody);
                if (root == null || !root.ContainsKey("results") || !(root["results"] is System.Collections.IEnumerable))
                {
                    return null;
                }

                double bestScore = -1.0;
                Dictionary<string, object> bestRecord = null;
                string bestMatchedTitle = "";

                foreach (object itemObj in (System.Collections.IEnumerable)root["results"])
                {
                    Dictionary<string, object> item = itemObj as Dictionary<string, object>;
                    if (item == null) continue;
                    Dictionary<string, object> rec = item.ContainsKey("record")
                        ? item["record"] as Dictionary<string, object> : null;
                    if (rec == null) continue;

                    List<string> candidateTitles = new List<string>();
                    string recTitle = WebUtility.HtmlDecode(GetDictString(rec, "title"));
                    string hitTitle = WebUtility.HtmlDecode(GetDictString(item, "hit_title"));
                    if (!string.IsNullOrWhiteSpace(recTitle)) candidateTitles.Add(recTitle);
                    if (!string.IsNullOrWhiteSpace(hitTitle)) candidateTitles.Add(hitTitle);

                    for (int i = 0; i < candidateTitles.Count; i++)
                    {
                        double score;
                        if (SynopsisService.IsStrictTitleMatch(title, candidateTitles[i], out score) && score > bestScore)
                        {
                            bestScore = score;
                            bestRecord = rec;
                            bestMatchedTitle = !string.IsNullOrWhiteSpace(recTitle) ? recTitle : candidateTitles[i];
                        }
                    }
                }

                if (bestRecord == null) return null;

                long seriesId = GetDictLong(bestRecord, "series_id", 0);
                if (seriesId > 0)
                {
                    string detailErr;
                    TagHit full = FetchMangaUpdatesById(seriesId, out detailErr);
                    if (full != null && full.Tags.Count > 0)
                    {
                        return full;
                    }
                }

                List<string> tags = ExtractMangaUpdatesTags(bestRecord);
                if (tags.Count == 0) return null;

                TagHit hit = new TagHit();
                hit.Tags = tags;
                hit.Source = "MangaUpdates";
                hit.MatchedTitle = bestMatchedTitle;
                return hit;
            }
            catch (Exception ex)
            {
                error = "MangaUpdates tag search failed: " + ex.Message;
                return null;
            }
        }

        private TagHit FetchJikanById(int malId, out string error)
        {
            error = null;
            try
            {
                string url = "https://api.jikan.moe/v4/manga/" + malId.ToString(CultureInfo.InvariantCulture);
                Dictionary<string, object> root = HttpGetJson(url);
                Dictionary<string, object> data = root != null && root.ContainsKey("data")
                    ? root["data"] as Dictionary<string, object> : null;
                if (data == null) return null;

                List<string> tags = ExtractJikanTags(data);
                if (tags.Count == 0) return null;

                TagHit hit = new TagHit();
                hit.Tags = tags;
                hit.Source = "MyAnimeList";
                hit.MatchedTitle = GetDictString(data, "title");
                return hit;
            }
            catch (WebException ex)
            {
                HttpWebResponse hresp = ex.Response as HttpWebResponse;
                if (hresp != null && hresp.StatusCode == HttpStatusCode.NotFound) return null;
                error = "MyAnimeList tag lookup failed: " + ex.Message;
                return null;
            }
            catch (Exception ex)
            {
                error = "MyAnimeList tag lookup failed: " + ex.Message;
                return null;
            }
        }

        private TagHit SearchJikan(string title, out string error)
        {
            error = null;
            try
            {
                string url = "https://api.jikan.moe/v4/manga?q=" + Uri.EscapeDataString(title) + "&limit=5";
                Dictionary<string, object> root = HttpGetJson(url);
                if (root == null || !root.ContainsKey("data") || !(root["data"] is System.Collections.IEnumerable))
                {
                    return null;
                }

                double bestScore = -1.0;
                TagHit bestHit = null;

                foreach (object itemObj in (System.Collections.IEnumerable)root["data"])
                {
                    Dictionary<string, object> item = itemObj as Dictionary<string, object>;
                    if (item == null) continue;
                    List<string> tags = ExtractJikanTags(item);
                    if (tags.Count == 0) continue;

                    List<string> titles = new List<string>();
                    AddIfNonEmpty(titles, GetDictString(item, "title"));
                    AddIfNonEmpty(titles, GetDictString(item, "title_english"));
                    AddIfNonEmpty(titles, GetDictString(item, "title_japanese"));
                    if (item.ContainsKey("title_synonyms") && item["title_synonyms"] is System.Collections.IEnumerable)
                    {
                        foreach (object syn in (System.Collections.IEnumerable)item["title_synonyms"])
                        {
                            AddIfNonEmpty(titles, syn != null ? Convert.ToString(syn) : "");
                        }
                    }
                    if (item.ContainsKey("titles") && item["titles"] is System.Collections.IEnumerable)
                    {
                        foreach (object tObj in (System.Collections.IEnumerable)item["titles"])
                        {
                            Dictionary<string, object> tDict = tObj as Dictionary<string, object>;
                            if (tDict != null)
                            {
                                AddIfNonEmpty(titles, GetDictString(tDict, "title"));
                            }
                        }
                    }

                    double itemBest = -1.0;
                    for (int i = 0; i < titles.Count; i++)
                    {
                        double score;
                        if (SynopsisService.IsStrictTitleMatch(title, titles[i], out score) && score > itemBest)
                        {
                            itemBest = score;
                        }
                    }

                    if (itemBest > bestScore)
                    {
                        bestScore = itemBest;
                        bestHit = new TagHit();
                        bestHit.Tags = tags;
                        bestHit.Source = "MyAnimeList";
                        bestHit.MatchedTitle = GetDictString(item, "title");
                    }
                }

                return bestHit;
            }
            catch (Exception ex)
            {
                error = "MyAnimeList tag search failed: " + ex.Message;
                return null;
            }
        }

        private void WaitForHostRateLimit(string url)
        {
            if (skipRateLimit || string.IsNullOrEmpty(url)) return;
            Uri parsed;
            if (!Uri.TryCreate(url, UriKind.Absolute, out parsed)) return;
            string host = parsed.Host;
            int gapMs = 400;
            if (string.Equals(host, "graphql.anilist.co", StringComparison.OrdinalIgnoreCase)) gapMs = 700;
            else if (string.Equals(host, "api.mangaupdates.com", StringComparison.OrdinalIgnoreCase)) gapMs = 450;
            else if (string.Equals(host, "api.jikan.moe", StringComparison.OrdinalIgnoreCase)) gapMs = 500;

            int waitMs = 0;
            lock (HostRateLock)
            {
                DateTime now = DateTime.UtcNow;
                DateTime nextAllowed;
                if (!NextAllowedUtcByHost.TryGetValue(host, out nextAllowed) || nextAllowed <= now)
                {
                    NextAllowedUtcByHost[host] = now.AddMilliseconds(gapMs);
                }
                else
                {
                    waitMs = (int)Math.Ceiling((nextAllowed - now).TotalMilliseconds);
                    NextAllowedUtcByHost[host] = nextAllowed.AddMilliseconds(gapMs);
                }
            }
            if (waitMs > 0) Thread.Sleep(waitMs);
        }

        private Dictionary<string, object> HttpGetJson(string url)
        {
            string raw;
            if (transport != null)
            {
                raw = transport("GET", url, null);
            }
            else
            {
                WaitForHostRateLimit(url);
                HttpWebRequest req = (HttpWebRequest)WebRequest.Create(url);
                req.Method = "GET";
                req.UserAgent = UserAgent;
                req.Accept = "application/json";
                req.Timeout = HttpTimeoutMs;
                req.ReadWriteTimeout = HttpTimeoutMs;
                using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
                using (StreamReader sr = new StreamReader(resp.GetResponseStream(), Encoding.UTF8))
                {
                    raw = sr.ReadToEnd();
                }
            }
            if (string.IsNullOrWhiteSpace(raw)) return null;
            return serializer.Deserialize<Dictionary<string, object>>(raw);
        }

        private Dictionary<string, object> HttpPostJson(string url, object bodyObj)
        {
            string jsonBody = serializer.Serialize(bodyObj);
            string raw;
            if (transport != null)
            {
                raw = transport("POST", url, jsonBody);
            }
            else
            {
                WaitForHostRateLimit(url);
                HttpWebRequest req = (HttpWebRequest)WebRequest.Create(url);
                req.Method = "POST";
                req.UserAgent = UserAgent;
                req.Accept = "application/json";
                req.ContentType = "application/json; charset=utf-8";
                req.Timeout = HttpTimeoutMs;
                req.ReadWriteTimeout = HttpTimeoutMs;
                byte[] payload = Encoding.UTF8.GetBytes(jsonBody);
                req.ContentLength = payload.Length;
                using (Stream reqStream = req.GetRequestStream())
                {
                    reqStream.Write(payload, 0, payload.Length);
                }
                using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
                using (StreamReader sr = new StreamReader(resp.GetResponseStream(), Encoding.UTF8))
                {
                    raw = sr.ReadToEnd();
                }
            }
            if (string.IsNullOrWhiteSpace(raw)) return null;
            return serializer.Deserialize<Dictionary<string, object>>(raw);
        }

        private static void AddIfNonEmpty(List<string> list, string val)
        {
            if (!string.IsNullOrWhiteSpace(val)) list.Add(val.Trim());
        }

        private static string GetDictString(Dictionary<string, object> dict, string key)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return "";
            return Convert.ToString(dict[key]) ?? "";
        }

        private static bool GetDictBool(Dictionary<string, object> dict, string key)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return false;
            object val = dict[key];
            if (val is bool) return (bool)val;
            bool parsed;
            return bool.TryParse(Convert.ToString(val, CultureInfo.InvariantCulture), out parsed) && parsed;
        }

        private static int GetDictInt(Dictionary<string, object> dict, string key, int defaultValue)
        {
            long v = GetDictLong(dict, key, defaultValue);
            if (v > int.MaxValue) return int.MaxValue;
            if (v < int.MinValue) return int.MinValue;
            return (int)v;
        }

        private static long GetDictLong(Dictionary<string, object> dict, string key, long defaultValue)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return defaultValue;
            object val = dict[key];
            try
            {
                if (val is long) return (long)val;
                if (val is int) return (int)val;
                if (val is decimal) return (long)Math.Round((decimal)val);
                if (val is double) return (long)Math.Round((double)val);
                long parsed;
                if (long.TryParse(Convert.ToString(val, CultureInfo.InvariantCulture), NumberStyles.Integer, CultureInfo.InvariantCulture, out parsed))
                {
                    return parsed;
                }
            }
            catch { }
            return defaultValue;
        }
    }

    class PanelBookmarkStore
    {
        private static readonly DateTime UnixEpochUtc = new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc);

        private readonly object storeLock = new object();
        private readonly string storePath;
        private readonly string syncStateDir;
        private readonly JavaScriptSerializer serializer = new JavaScriptSerializer();

        public PanelBookmarkStore()
            : this(BridgeHelper.GetPanelBookmarksPath(), BridgeHelper.GetSyncStateDir())
        {
        }

        public PanelBookmarkStore(string storePath, string syncStateDir)
        {
            this.storePath = string.IsNullOrEmpty(storePath) ? BridgeHelper.GetPanelBookmarksPath() : storePath;
            this.syncStateDir = string.IsNullOrEmpty(syncStateDir) ? BridgeHelper.GetSyncStateDir() : syncStateDir;
            serializer.MaxJsonLength = 8 * 1024 * 1024;
        }

        public List<Dictionary<string, object>> List()
        {
            lock (storeLock)
            {
                List<Dictionary<string, object>> local = LoadLocalLocked();
                List<Dictionary<string, object>> merged = new List<Dictionary<string, object>>();
                HashSet<string> seenIds = new HashSet<string>(StringComparer.Ordinal);
                HashSet<string> seenComposite = new HashSet<string>(StringComparer.Ordinal);

                for (int i = 0; i < local.Count; i++)
                {
                    Dictionary<string, object> item = NormalizeBookmark(local[i]);
                    string id = Convert.ToString(item["id"]);
                    string comp = BuildCompositeKey(item);
                    if (!string.IsNullOrEmpty(id)) seenIds.Add(id);
                    if (!string.IsNullOrEmpty(comp)) seenComposite.Add(comp);
                    merged.Add(item);
                }

                // Read-only merge from any cached Drive sync bookmarks if present (ZERO writes to Drive sync files)
                List<Dictionary<string, object>> cachedDrive = ReadCachedDriveSyncBookmarksReadOnly();
                for (int i = 0; i < cachedDrive.Count; i++)
                {
                    Dictionary<string, object> item = cachedDrive[i];
                    string id = Convert.ToString(item["id"]);
                    string comp = BuildCompositeKey(item);
                    if ((!string.IsNullOrEmpty(id) && seenIds.Contains(id)) ||
                        (!string.IsNullOrEmpty(comp) && seenComposite.Contains(comp)))
                    {
                        continue;
                    }
                    if (!string.IsNullOrEmpty(id)) seenIds.Add(id);
                    if (!string.IsNullOrEmpty(comp)) seenComposite.Add(comp);
                    merged.Add(item);
                }

                merged.Sort(delegate(Dictionary<string, object> a, Dictionary<string, object> b)
                {
                    long ta = ToLong(a.ContainsKey("createdAt") ? a["createdAt"] : null, 0);
                    long tb = ToLong(b.ContainsKey("createdAt") ? b["createdAt"] : null, 0);
                    return tb.CompareTo(ta);
                });

                return merged;
            }
        }

        public Dictionary<string, object> Add(Dictionary<string, object> input)
        {
            if (input == null)
            {
                throw new ArgumentException("Invalid bookmark payload.");
            }

            long nowMs = (long)(DateTime.UtcNow - UnixEpochUtc).TotalMilliseconds;
            Dictionary<string, object> entry = new Dictionary<string, object>();
            entry["id"] = "bm_" + Guid.NewGuid().ToString("N");
            entry["mangaId"] = ToNullableInt(input.ContainsKey("mangaId") ? input["mangaId"] : null);
            entry["mangaKey"] = ToStr(input.ContainsKey("mangaKey") ? input["mangaKey"] : null);
            entry["mangaTitle"] = ToStr(input.ContainsKey("mangaTitle") ? input["mangaTitle"] : null);
            entry["chapterId"] = ToNullableInt(input.ContainsKey("chapterId") ? input["chapterId"] : null);
            entry["chapterUrl"] = ToStr(input.ContainsKey("chapterUrl") ? input["chapterUrl"] : null);
            entry["chapterName"] = ToStr(input.ContainsKey("chapterName") ? input["chapterName"] : null);
            int pageIdx = ToInt(input.ContainsKey("pageIndex") ? input["pageIndex"] : null, 0);
            entry["pageIndex"] = pageIdx < 0 ? 0 : pageIdx;
            entry["note"] = ToStr(input.ContainsKey("note") ? input["note"] : null);
            entry["createdAt"] = nowMs;

            lock (storeLock)
            {
                List<Dictionary<string, object>> local = LoadLocalLocked();
                local.Add(entry);
                SaveLocalLocked(local);
            }
            return entry;
        }

        public bool Delete(string id)
        {
            string targetId = (id ?? "").Trim();
            if (targetId.Length == 0)
            {
                throw new ArgumentException("Expected non-empty 'id'.");
            }

            lock (storeLock)
            {
                List<Dictionary<string, object>> local = LoadLocalLocked();
                List<Dictionary<string, object>> kept = new List<Dictionary<string, object>>(local.Count);
                bool removed = false;
                for (int i = 0; i < local.Count; i++)
                {
                    Dictionary<string, object> item = local[i];
                    string curId = item != null && item.ContainsKey("id") && item["id"] != null
                        ? Convert.ToString(item["id"]).Trim() : "";
                    if (string.Equals(curId, targetId, StringComparison.Ordinal))
                    {
                        removed = true;
                        continue;
                    }
                    kept.Add(item);
                }
                if (removed)
                {
                    SaveLocalLocked(kept);
                }
                return removed;
            }
        }

        private List<Dictionary<string, object>> LoadLocalLocked()
        {
            List<Dictionary<string, object>> list = new List<Dictionary<string, object>>();
            if (!File.Exists(storePath)) return list;
            try
            {
                string raw = File.ReadAllText(storePath, Encoding.UTF8);
                if (string.IsNullOrWhiteSpace(raw)) return list;

                object parsed = serializer.DeserializeObject(raw);
                System.Collections.IEnumerable seq = null;
                Dictionary<string, object> rootDict = parsed as Dictionary<string, object>;
                if (rootDict != null && rootDict.ContainsKey("bookmarks"))
                {
                    seq = rootDict["bookmarks"] as System.Collections.IEnumerable;
                }
                else if (parsed is System.Collections.IEnumerable)
                {
                    seq = (System.Collections.IEnumerable)parsed;
                }

                if (seq != null)
                {
                    foreach (object itemObj in seq)
                    {
                        Dictionary<string, object> d = itemObj as Dictionary<string, object>;
                        if (d != null)
                        {
                            list.Add(NormalizeBookmark(d));
                        }
                    }
                }
            }
            catch { }
            return list;
        }

        private void SaveLocalLocked(List<Dictionary<string, object>> items)
        {
            Dictionary<string, object> wrapper = new Dictionary<string, object>();
            wrapper["bookmarks"] = items;
            BridgeHelper.AtomicWriteText(storePath, serializer.Serialize(wrapper));
        }

        private List<Dictionary<string, object>> ReadCachedDriveSyncBookmarksReadOnly()
        {
            List<Dictionary<string, object>> result = new List<Dictionary<string, object>>();
            if (string.IsNullOrEmpty(syncStateDir) || !Directory.Exists(syncStateDir)) return result;

            string[] candidateFiles = new string[]
            {
                Path.Combine(syncStateDir, "sync_snapshot.json"),
                Path.Combine(syncStateDir, "tachimeowmi_sync_v1.json")
            };

            for (int f = 0; f < candidateFiles.Length; f++)
            {
                string path = candidateFiles[f];
                if (!File.Exists(path)) continue;
                try
                {
                    string raw = File.ReadAllText(path, Encoding.UTF8);
                    if (string.IsNullOrWhiteSpace(raw)) continue;
                    Dictionary<string, object> root = serializer.Deserialize<Dictionary<string, object>>(raw);
                    if (root == null || !root.ContainsKey("panelBookmarks")) continue;
                    System.Collections.IEnumerable seq = root["panelBookmarks"] as System.Collections.IEnumerable;
                    if (seq == null) continue;

                    foreach (object obj in seq)
                    {
                        Dictionary<string, object> src = obj as Dictionary<string, object>;
                        if (src == null) continue;

                        string bmKey = ToStr(src.ContainsKey("bookmarkKey") ? src["bookmarkKey"] : null);
                        long sourceId = ToLong(src.ContainsKey("source") ? src["source"] : null, 0);
                        string mangaUrl = ToStr(src.ContainsKey("mangaUrl") ? src["mangaUrl"] : null);
                        string chapterUrl = ToStr(src.ContainsKey("chapterUrl") ? src["chapterUrl"] : null);
                        string mangaKey = ToStr(src.ContainsKey("mangaKey") ? src["mangaKey"] : null);
                        if (string.IsNullOrEmpty(mangaKey) && !string.IsNullOrEmpty(mangaUrl))
                        {
                            mangaKey = sourceId.ToString(CultureInfo.InvariantCulture) + "|" + mangaUrl;
                        }
                        int pageIndex = ToInt(src.ContainsKey("pageIndex") ? src["pageIndex"] : null, 0);
                        long createdAt = ToLong(src.ContainsKey("createdAt") ? src["createdAt"] : null, 0);
                        string id = !string.IsNullOrEmpty(bmKey)
                            ? ("sync:" + bmKey)
                            : ("sync:" + mangaKey + "|" + chapterUrl + "|" + pageIndex.ToString(CultureInfo.InvariantCulture));

                        Dictionary<string, object> converted = new Dictionary<string, object>();
                        converted["id"] = id;
                        converted["mangaId"] = null;
                        converted["mangaKey"] = mangaKey;
                        converted["mangaTitle"] = ToStr(src.ContainsKey("mangaTitle") ? src["mangaTitle"] : null);
                        converted["chapterId"] = null;
                        converted["chapterUrl"] = chapterUrl;
                        string chName = ToStr(src.ContainsKey("chapterName") ? src["chapterName"] : null);
                        if (string.IsNullOrEmpty(chName))
                        {
                            chName = ToStr(src.ContainsKey("chapterTitle") ? src["chapterTitle"] : null);
                        }
                        converted["chapterName"] = chName;
                        converted["pageIndex"] = pageIndex < 0 ? 0 : pageIndex;
                        converted["note"] = ToStr(src.ContainsKey("note") ? src["note"] : null);
                        converted["createdAt"] = createdAt;
                        result.Add(converted);
                    }
                }
                catch { }
            }

            return result;
        }

        private static Dictionary<string, object> NormalizeBookmark(Dictionary<string, object> src)
        {
            Dictionary<string, object> norm = new Dictionary<string, object>();
            string id = ToStr(src.ContainsKey("id") ? src["id"] : null);
            if (string.IsNullOrEmpty(id)) id = "bm_" + Guid.NewGuid().ToString("N");
            norm["id"] = id;
            norm["mangaId"] = ToNullableInt(src.ContainsKey("mangaId") ? src["mangaId"] : null);
            norm["mangaKey"] = ToStr(src.ContainsKey("mangaKey") ? src["mangaKey"] : null);
            norm["mangaTitle"] = ToStr(src.ContainsKey("mangaTitle") ? src["mangaTitle"] : null);
            norm["chapterId"] = ToNullableInt(src.ContainsKey("chapterId") ? src["chapterId"] : null);
            norm["chapterUrl"] = ToStr(src.ContainsKey("chapterUrl") ? src["chapterUrl"] : null);
            norm["chapterName"] = ToStr(src.ContainsKey("chapterName") ? src["chapterName"] : null);
            int pageIdx = ToInt(src.ContainsKey("pageIndex") ? src["pageIndex"] : null, 0);
            norm["pageIndex"] = pageIdx < 0 ? 0 : pageIdx;
            norm["note"] = ToStr(src.ContainsKey("note") ? src["note"] : null);
            norm["createdAt"] = ToLong(src.ContainsKey("createdAt") ? src["createdAt"] : null, 0);
            return norm;
        }

        private static string BuildCompositeKey(Dictionary<string, object> bm)
        {
            string mk = ToStr(bm.ContainsKey("mangaKey") ? bm["mangaKey"] : null);
            string cu = ToStr(bm.ContainsKey("chapterUrl") ? bm["chapterUrl"] : null);
            int pi = ToInt(bm.ContainsKey("pageIndex") ? bm["pageIndex"] : null, 0);
            if (string.IsNullOrEmpty(mk) || string.IsNullOrEmpty(cu)) return "";
            return mk + "|" + cu + "|" + pi.ToString(CultureInfo.InvariantCulture);
        }

        private static string ToStr(object val)
        {
            if (val == null) return "";
            return Convert.ToString(val) ?? "";
        }

        private static object ToNullableInt(object val)
        {
            if (val == null) return null;
            try
            {
                if (val is int) return (int)val;
                if (val is long)
                {
                    long lv = (long)val;
                    if (lv >= int.MinValue && lv <= int.MaxValue) return (int)lv;
                    return null;
                }
                if (val is double)
                {
                    double dv = (double)val;
                    if (!double.IsNaN(dv) && !double.IsInfinity(dv)) return (int)Math.Round(dv);
                    return null;
                }
                string s = Convert.ToString(val, CultureInfo.InvariantCulture).Trim();
                if (s.Length == 0) return null;
                int parsed;
                if (int.TryParse(s, NumberStyles.Integer, CultureInfo.InvariantCulture, out parsed))
                {
                    return parsed;
                }
            }
            catch { }
            return null;
        }

        private static int ToInt(object val, int defaultValue)
        {
            object nullable = ToNullableInt(val);
            return nullable is int ? (int)nullable : defaultValue;
        }

        private static long ToLong(object val, long defaultValue)
        {
            if (val == null) return defaultValue;
            try
            {
                if (val is long) return (long)val;
                if (val is int) return (int)val;
                if (val is double) return (long)Math.Round((double)val);
                long parsed;
                if (long.TryParse(Convert.ToString(val, CultureInfo.InvariantCulture), NumberStyles.Integer, CultureInfo.InvariantCulture, out parsed))
                {
                    return parsed;
                }
            }
            catch { }
            return defaultValue;
        }
    }

    // <mangadex-follows>
    // ACCT-003 MangaDex Follows. The web UI cannot ask MangaDex anything itself (MangaDex gives other
    // sites no cross-origin access), so the launcher makes these few fixed requests for it. This is
    // not a general relay: the only addresses ever contacted are the ones built in this class, and
    // nothing is ever changed on the MangaDex account. The web UI never sees a token.
    class MangaDexHttpResult
    {
        public int Status;
        public string Body = "";
        public string RetryAfter = "";
    }

    /// <summary>Sends one request. bearerToken and formBody are null when not used.</summary>
    delegate MangaDexHttpResult MangaDexTransport(string method, string url, string bearerToken, string formBody);

    class MangaDexRelayException : Exception
    {
        public readonly string Code;
        public readonly int UpstreamStatus;
        public readonly long RetryAtEpochSeconds;
        public readonly string UpstreamDetail;
        public readonly string UpstreamStep;

        public MangaDexRelayException(string code, int upstreamStatus, long retryAtEpochSeconds)
            : this(code, upstreamStatus, retryAtEpochSeconds, null, null)
        {
        }

        public MangaDexRelayException(string code, int upstreamStatus, long retryAtEpochSeconds, string upstreamDetail, string upstreamStep)
            : base(code)
        {
            Code = code;
            UpstreamStatus = upstreamStatus;
            RetryAtEpochSeconds = retryAtEpochSeconds;
            UpstreamDetail = upstreamDetail;
            UpstreamStep = upstreamStep;
        }
    }

    class MangaDexService
    {
        public const string ApiBase = "https://api.mangadex.org";
        public const string TokenUrl = "https://auth.mangadex.org/realms/mangadex/protocol/openid-connect/token";
        public const int DefaultRequestGapMs = 350;

        public const string CodeSignInRequired = "SIGN_IN_REQUIRED";
        public const string CodeInvalidCredentials = "INVALID_CREDENTIALS";
        public const string CodeRateLimited = "RATE_LIMITED";
        public const string CodeServerError = "SERVER_ERROR";
        public const string CodeBadResponse = "BAD_RESPONSE";
        public const string CodeNetwork = "NETWORK";
        public const string CodeStoreFailed = "STORE_FAILED";
        public const string CodeInvalidListId = "INVALID_LIST_ID";
        public const string CodeListNotFound = "LIST_NOT_FOUND";

        public const string StepFollows = "follows";
        public const string StepStatuses = "statuses";
        public const string StepDetails = "details";
        public const int MaxUpstreamDetailLength = 160;
        public const int MaxPublicDetailIds = 5000;
        private const int MinDetailChunkSize = 25;

        private const int PageSize = 100;
        private const int MaxCollectionWindow = 10000;
        private const int DefaultTokenLifetimeSeconds = 900;
        private const int ExpiryMarginSeconds = 30;
        private const string StorePrefix = "v1:";
        private const string CoverArt = "cover_art";
        private static readonly string[] ContentRatings = new string[] { "safe", "suggestive", "erotica", "pornographic" };
        private static readonly Regex IdPattern = new Regex(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
            RegexOptions.CultureInvariant);
        private static readonly Regex ListPathPattern = new Regex(
            "^/list/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})(?:/[^/?#]*)?/?$",
            RegexOptions.CultureInvariant);
        private static readonly Regex BearerTokenPattern = new Regex(
            @"\bBearer\s+\S+",
            RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);
        private static readonly Regex JwtPattern = new Regex(
            @"\beyJ[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}(?:\.[A-Za-z0-9_-]*)?",
            RegexOptions.CultureInvariant);
        private static readonly Regex UrlPattern = new Regex(
            @"(?:https?|ftp)://\S+|\bwww\.\S+",
            RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);
        private static readonly Regex SensitiveFieldPattern = new Regex(
            @"\b(?:password|client_secret|refresh_token|access_token|id_token|api_key|authorization|secret)\s*[:=]",
            RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);
        private static readonly Regex WhitespaceRunPattern = new Regex(
            @"\s+",
            RegexOptions.CultureInvariant);

        private readonly object gate = new object();
        private readonly string storePath;
        private readonly MangaDexTransport transport;
        private readonly int requestGapMs;
        private readonly JavaScriptSerializer serializer = new JavaScriptSerializer();
        private string accessToken = "";
        private DateTime accessTokenExpiresUtc = DateTime.MinValue;
        private DateTime lastRequestUtc = DateTime.MinValue;

        public MangaDexService(string storePath, MangaDexTransport transport, int requestGapMs)
        {
            this.storePath = storePath;
            this.transport = transport;
            this.requestGapMs = requestGapMs < 0 ? 0 : requestGapMs;
            this.serializer.MaxJsonLength = 16 * 1024 * 1024;
        }

        // ---- What the web UI can ask for -----------------------------------------------------

        public Dictionary<string, object> GetStatus()
        {
            lock (gate)
            {
                Dictionary<string, object> result = new Dictionary<string, object>();
                try
                {
                    Dictionary<string, string> saved = LoadSaved();
                    result["ok"] = true;
                    result["signedIn"] = saved != null && Get(saved, "refreshToken").Length > 0;
                    result["clientSaved"] = saved != null;
                }
                catch (Exception ex)
                {
                    return Failure(ex);
                }
                return result;
            }
        }

        /// <summary>
        /// Signs in once with the account password and the user's own personal client. Only the
        /// refresh token and the client id and secret are saved; the password is not kept anywhere.
        /// When the client id and secret are left empty, the saved ones are used.
        /// </summary>
        public Dictionary<string, object> SignIn(string username, string password, string clientId, string clientSecret)
        {
            lock (gate)
            {
                try
                {
                    string user = (username ?? "").Trim();
                    string id = (clientId ?? "").Trim();
                    string secret = (clientSecret ?? "").Trim();
                    string pass = password ?? "";
                    if (id.Length == 0 && secret.Length == 0)
                    {
                        Dictionary<string, string> saved = LoadSaved();
                        if (saved != null)
                        {
                            id = Get(saved, "clientId");
                            secret = Get(saved, "clientSecret");
                        }
                    }
                    if (user.Length == 0 || pass.Length == 0 || id.Length == 0 || secret.Length == 0)
                    {
                        throw new MangaDexRelayException(CodeInvalidCredentials, 0, 0);
                    }

                    MangaDexHttpResult response = Send("POST", TokenUrl, null, Form(
                        "grant_type", "password",
                        "username", user,
                        "password", pass,
                        "client_id", id,
                        "client_secret", secret));
                    if (response.Status == 400 || response.Status == 401)
                    {
                        throw new MangaDexRelayException(CodeInvalidCredentials, response.Status, 0);
                    }
                    if (response.Status < 200 || response.Status > 299) throw ErrorFor(response);

                    Dictionary<string, object> reply = ParseObject(response.Body);
                    string newAccess = Str(reply, "access_token");
                    string newRefresh = Str(reply, "refresh_token");
                    if (newAccess.Length == 0 || newRefresh.Length == 0)
                    {
                        throw new MangaDexRelayException(CodeBadResponse, response.Status, 0);
                    }

                    Dictionary<string, string> toSave = new Dictionary<string, string>();
                    toSave["clientId"] = id;
                    toSave["clientSecret"] = secret;
                    toSave["refreshToken"] = newRefresh;
                    Save(toSave);
                    RememberAccessToken(newAccess, Int(reply, "expires_in", DefaultTokenLifetimeSeconds));

                    Dictionary<string, object> result = new Dictionary<string, object>();
                    result["ok"] = true;
                    result["signedIn"] = true;
                    result["clientSaved"] = true;
                    return result;
                }
                catch (Exception ex)
                {
                    return Failure(ex);
                }
            }
        }

        /// <summary>Forgets the saved sign-in on this PC. Nothing changes on the MangaDex account.</summary>
        public Dictionary<string, object> SignOut()
        {
            lock (gate)
            {
                accessToken = "";
                accessTokenExpiresUtc = DateTime.MinValue;
                try
                {
                    if (File.Exists(storePath)) File.Delete(storePath);
                }
                catch (Exception ex)
                {
                    return Failure(new MangaDexRelayException(CodeStoreFailed, 0, 0), ex);
                }
                Dictionary<string, object> result = new Dictionary<string, object>();
                result["ok"] = true;
                result["signedIn"] = false;
                result["clientSaved"] = false;
                return result;
            }
        }

        /// <summary>
        /// Everything the account follows, every reading status, and the name and cover of titles
        /// that only have a status. The web UI merges the three lists and decides what to show.
        /// </summary>
        public Dictionary<string, object> FetchLibrary()
        {
            lock (gate)
            {
                try
                {
                    List<object> follows = FetchFollows();
                    Dictionary<string, object> statuses = FetchStatuses();

                    HashSet<string> known = new HashSet<string>(StringComparer.Ordinal);
                    foreach (object item in follows)
                    {
                        known.Add((string)((Dictionary<string, object>)item)["id"]);
                    }
                    List<string> missing = new List<string>();
                    foreach (string rawId in statuses.Keys)
                    {
                        string id = NormalizeId(rawId);
                        if (id != null && !known.Contains(id) && !missing.Contains(id)) missing.Add(id);
                    }
                    List<object> details = FetchDetails(missing);

                    Dictionary<string, object> result = new Dictionary<string, object>();
                    result["ok"] = true;
                    result["follows"] = follows;
                    result["statuses"] = statuses;
                    result["details"] = details;
                    return result;
                }
                catch (Exception ex)
                {
                    return Failure(ex);
                }
            }
        }

        /// <summary>
        /// Loads a public MangaDex custom list and its title details without any account token.
        /// Never reads stored credentials and never sends an Authorization header.
        /// </summary>
        public Dictionary<string, object> FetchPublicList(string listIdOrUrl)
        {
            string listId = ParseListId(listIdOrUrl);
            if (listId == null)
            {
                Dictionary<string, object> invalid = new Dictionary<string, object>();
                invalid["ok"] = false;
                invalid["code"] = CodeInvalidListId;
                return invalid;
            }

            lock (gate)
            {
                try
                {
                    MangaDexHttpResult response = Send("GET", ApiBase + "/list/" + listId, null, null);
                    if (response.Status == 404 || response.Status == 403)
                    {
                        Dictionary<string, object> notFound = new Dictionary<string, object>();
                        notFound["ok"] = false;
                        notFound["code"] = CodeListNotFound;
                        notFound["upstreamStatus"] = response.Status;
                        return notFound;
                    }
                    if (response.Status < 200 || response.Status > 299)
                    {
                        throw ErrorFor(response);
                    }

                    Dictionary<string, object> reply = ParseObject(response.Body);
                    Dictionary<string, object> data = Obj(reply, "data");
                    if (data == null)
                    {
                        throw new MangaDexRelayException(CodeBadResponse, response.Status, 0);
                    }
                    Dictionary<string, object> attributes = Obj(data, "attributes");
                    string listName = attributes == null ? "" : Str(attributes, "name");

                    List<string> rawIds = new List<string>();
                    foreach (object rel in List(data, "relationships"))
                    {
                        Dictionary<string, object> relationship = rel as Dictionary<string, object>;
                        if (relationship == null || !string.Equals(Str(relationship, "type"), "manga", StringComparison.Ordinal))
                        {
                            continue;
                        }
                        string mangaId = Str(relationship, "id");
                        if (mangaId.Length > 0) rawIds.Add(mangaId);
                    }

                    List<string> ids = NormalizePublicIds(rawIds);
                    List<object> titles = ids.Count == 0
                        ? new List<object>()
                        : FetchDetailsWithGetter(ids, delegate(string url, string step) { return PublicGet(url, step); });

                    Dictionary<string, object> result = new Dictionary<string, object>();
                    result["ok"] = true;
                    result["listId"] = listId;
                    result["listName"] = listName;
                    result["titles"] = titles;
                    return result;
                }
                catch (Exception ex)
                {
                    return Failure(ex);
                }
            }
        }

        /// <summary>
        /// Fetches manga details for up to 5000 unique normalized UUIDs without any account token.
        /// Never reads stored credentials and never sends an Authorization header.
        /// </summary>
        public Dictionary<string, object> FetchPublicDetails(IEnumerable<string> rawIds)
        {
            lock (gate)
            {
                try
                {
                    List<string> ids = NormalizePublicIds(rawIds);
                    List<object> titles = ids.Count == 0
                        ? new List<object>()
                        : FetchDetailsWithGetter(ids, delegate(string url, string step) { return PublicGet(url, step); });

                    Dictionary<string, object> result = new Dictionary<string, object>();
                    result["ok"] = true;
                    result["titles"] = titles;
                    return result;
                }
                catch (Exception ex)
                {
                    return Failure(ex);
                }
            }
        }

        // ---- Rules that can be checked without a network ---------------------------------------

        /// <summary>The ID in lower case, or null when the value is not exactly a MangaDex ID.</summary>
        public static string NormalizeId(string value)
        {
            if (value == null || !IdPattern.IsMatch(value)) return null;
            return value.ToLowerInvariant();
        }

        /// <summary>
        /// Parses a bare MangaDex list UUID or a mangadex.org/www.mangadex.org /list/&lt;uuid&gt; URL
        /// (with optional slug, trailing slash, query, or hash). Returns lowercase UUID or null.
        /// </summary>
        public static string ParseListId(string input)
        {
            if (input == null) return null;
            string trimmed = input.Trim();
            if (trimmed.Length == 0) return null;

            string bare = NormalizeId(trimmed);
            if (bare != null) return bare;

            if (trimmed.IndexOf('\\') >= 0) return null;
            Uri parsed;
            if (!Uri.TryCreate(trimmed, UriKind.Absolute, out parsed)) return null;
            if (!string.Equals(parsed.Scheme, "https", StringComparison.OrdinalIgnoreCase) &&
                !string.Equals(parsed.Scheme, "http", StringComparison.OrdinalIgnoreCase))
            {
                return null;
            }
            if (!string.IsNullOrEmpty(parsed.UserInfo)) return null;
            if (!parsed.IsDefaultPort) return null;
            if (!string.Equals(parsed.Host, "mangadex.org", StringComparison.OrdinalIgnoreCase) &&
                !string.Equals(parsed.Host, "www.mangadex.org", StringComparison.OrdinalIgnoreCase))
            {
                return null;
            }

            Match match = ListPathPattern.Match(parsed.AbsolutePath);
            if (!match.Success) return null;
            return match.Groups[1].Value.ToLowerInvariant();
        }

        private static List<string> NormalizePublicIds(IEnumerable<string> rawIds)
        {
            List<string> result = new List<string>();
            if (rawIds == null) return result;
            HashSet<string> seen = new HashSet<string>(StringComparer.Ordinal);
            foreach (string raw in rawIds)
            {
                string id = NormalizeId(raw == null ? null : raw.Trim());
                if (id != null && seen.Add(id))
                {
                    result.Add(id);
                    if (result.Count >= MaxPublicDetailIds) break;
                }
            }
            return result;
        }

        /// <summary>
        /// True only for https requests to MangaDex's API and sign-in hosts. The account token must
        /// never go to the image hosts or to any other site, so every request is checked against this.
        /// </summary>
        public static bool ShouldSendAuth(string url)
        {
            if (string.IsNullOrEmpty(url)) return false;
            Uri parsed;
            if (!Uri.TryCreate(url, UriKind.Absolute, out parsed)) return false;
            if (!string.Equals(parsed.Scheme, "https", StringComparison.Ordinal)) return false;
            if (!string.IsNullOrEmpty(parsed.UserInfo)) return false;
            if (!parsed.IsDefaultPort) return false;
            if (url.IndexOf('\\') >= 0) return false;
            return string.Equals(parsed.Host, "api.mangadex.org", StringComparison.Ordinal) ||
                   string.Equals(parsed.Host, "auth.mangadex.org", StringComparison.Ordinal);
        }

        public static string NormalizeUpstreamStep(string step)
        {
            if (step == StepFollows || step == StepStatuses || step == StepDetails) return step;
            return null;
        }

        /// <summary>
        /// Extracts a safe, sanitized message from valid MangaDex error JSON errors[0].detail
        /// (falling back to errors[0].title). Returns null if absent, invalid JSON, or unsafe.
        /// </summary>
        public static string ExtractUpstreamDetail(string responseBody)
        {
            if (string.IsNullOrWhiteSpace(responseBody)) return null;
            Dictionary<string, object> parsed;
            try
            {
                JavaScriptSerializer js = new JavaScriptSerializer();
                parsed = js.DeserializeObject(responseBody) as Dictionary<string, object>;
            }
            catch (Exception)
            {
                return null;
            }
            if (parsed == null) return null;
            List<object> errors = List(parsed, "errors");
            if (errors.Count == 0) return null;
            Dictionary<string, object> first = errors[0] as Dictionary<string, object>;
            if (first == null) return null;
            string raw = Str(first, "detail");
            if (string.IsNullOrWhiteSpace(raw)) raw = Str(first, "title");
            return SanitizeUpstreamDetail(raw);
        }

        /// <summary>
        /// Strips Bearer/JWT tokens, URLs, and control characters, refuses credential key/value
        /// patterns, collapses whitespace, trims, and caps at 160 chars.
        /// </summary>
        public static string SanitizeUpstreamDetail(string raw)
        {
            if (string.IsNullOrWhiteSpace(raw)) return null;
            if (SensitiveFieldPattern.IsMatch(raw)) return null;

            StringBuilder cleanedChars = new StringBuilder(raw.Length);
            for (int i = 0; i < raw.Length; i++)
            {
                char c = raw[i];
                if (char.IsControl(c))
                {
                    cleanedChars.Append(' ');
                }
                else
                {
                    cleanedChars.Append(c);
                }
            }

            string text = cleanedChars.ToString();
            text = BearerTokenPattern.Replace(text, " ");
            text = JwtPattern.Replace(text, " ");
            text = UrlPattern.Replace(text, " ");
            if (SensitiveFieldPattern.IsMatch(text)) return null;
            text = WhitespaceRunPattern.Replace(text, " ").Trim();
            if (text.Length == 0) return null;
            if (text.Length > MaxUpstreamDetailLength)
            {
                text = text.Substring(0, MaxUpstreamDetailLength).Trim();
            }
            return text.Length == 0 ? null : text;
        }

        // ---- Requests ------------------------------------------------------------------------

        private List<object> FetchFollows()
        {
            List<object> titles = new List<object>();
            int offset = 0;
            while (offset < MaxCollectionWindow)
            {
                int limit = Math.Min(PageSize, MaxCollectionWindow - offset);
                if (limit <= 0) break;
                string url = ApiBase + "/user/follows/manga?limit=" + limit + "&offset=" + offset +
                             "&" + Param("includes[]", CoverArt);
                Dictionary<string, object> reply = ParseObject(AuthorizedGet(url, StepFollows), StepFollows);
                List<object> page = List(reply, "data");
                if (page.Count == 0) break;
                foreach (object element in page)
                {
                    Dictionary<string, object> title = ParseTitle(element);
                    if (title != null) titles.Add(title);
                }
                // Advance by what actually arrived, never by what was asked for.
                offset += page.Count;
                int total = Int(reply, "total", -1);
                if (total < 0 || offset >= total) break;
            }
            return titles;
        }

        private Dictionary<string, object> FetchStatuses()
        {
            Dictionary<string, object> result = new Dictionary<string, object>();
            Dictionary<string, object> reply = ParseObject(AuthorizedGet(ApiBase + "/manga/status", StepStatuses), StepStatuses);
            object raw;
            // MangaDex sends an empty list instead of an empty object when the account has no statuses.
            if (!reply.TryGetValue("statuses", out raw)) return result;
            Dictionary<string, object> statuses = raw as Dictionary<string, object>;
            if (statuses == null) return result;
            foreach (KeyValuePair<string, object> pair in statuses)
            {
                string id = NormalizeId(pair.Key);
                string value = pair.Value as string;
                if (id != null && value != null) result[id] = value;
            }
            return result;
        }

        private List<object> FetchDetails(List<string> ids)
        {
            return FetchDetailsWithGetter(ids, delegate(string url, string step) { return AuthorizedGet(url, step); });
        }

        private List<object> FetchDetailsWithGetter(List<string> ids, Func<string, string, string> get)
        {
            List<object> titles = new List<object>();
            for (int start = 0; start < ids.Count; start += PageSize)
            {
                int count = Math.Min(PageSize, ids.Count - start);
                List<string> chunk = ids.GetRange(start, count);
                FetchDetailsBatch(chunk, titles, get);
            }
            return titles;
        }

        private void FetchDetailsBatch(List<string> batch, List<object> output, Func<string, string, string> get)
        {
            if (batch == null || batch.Count == 0) return;
            StringBuilder query = new StringBuilder();
            query.Append("limit=").Append(Math.Min(PageSize, batch.Count));
            query.Append('&').Append(Param("includes[]", CoverArt));
            // The API leaves adult titles out unless every rating is asked for by name.
            foreach (string rating in ContentRatings)
            {
                query.Append('&').Append(Param("contentRating[]", rating));
            }
            for (int i = 0; i < batch.Count; i++)
            {
                query.Append('&').Append(Param("ids[]", batch[i]));
            }
            string body;
            try
            {
                body = get(ApiBase + "/manga?" + query, StepDetails);
            }
            catch (MangaDexRelayException ex)
            {
                if (ex.UpstreamStatus == 400)
                {
                    if (batch.Count > MinDetailChunkSize)
                    {
                        int mid = batch.Count / 2;
                        FetchDetailsBatch(batch.GetRange(0, mid), output, get);
                        FetchDetailsBatch(batch.GetRange(mid, batch.Count - mid), output, get);
                    }
                    // Skip unresolvable <= 25 batches so follows/statuses still load cleanly.
                    return;
                }
                throw;
            }
            Dictionary<string, object> reply = ParseObject(body, StepDetails);
            foreach (object element in List(reply, "data"))
            {
                Dictionary<string, object> title = ParseTitle(element);
                if (title != null) output.Add(title);
            }
        }

        private string PublicGet(string url, string step)
        {
            MangaDexHttpResult response = Send("GET", url, null, null);
            if (response.Status < 200 || response.Status > 299)
            {
                throw ErrorFor(response, NormalizeUpstreamStep(step));
            }
            return response.Body;
        }

        private string AuthorizedGet(string url, string step)
        {
            string normalizedStep = NormalizeUpstreamStep(step);
            MangaDexHttpResult response;
            try
            {
                response = Send("GET", url, CurrentAccessToken(false), null);
                if (response.Status == 401)
                {
                    // The token ran out early: get one new token and try exactly once more.
                    response = Send("GET", url, CurrentAccessToken(true), null);
                    if (response.Status == 401)
                    {
                        ForgetSession();
                        throw new MangaDexRelayException(CodeSignInRequired, 401, 0, null, normalizedStep);
                    }
                }
            }
            catch (MangaDexRelayException ex)
            {
                if (normalizedStep != null && string.IsNullOrEmpty(ex.UpstreamStep))
                {
                    throw new MangaDexRelayException(ex.Code, ex.UpstreamStatus, ex.RetryAtEpochSeconds, ex.UpstreamDetail, normalizedStep);
                }
                throw;
            }
            if (response.Status < 200 || response.Status > 299) throw ErrorFor(response, normalizedStep);
            return response.Body;
        }

        private string CurrentAccessToken(bool forceRefresh)
        {
            if (!forceRefresh && accessToken.Length > 0 &&
                DateTime.UtcNow < accessTokenExpiresUtc.AddSeconds(-ExpiryMarginSeconds))
            {
                return accessToken;
            }

            Dictionary<string, string> saved = LoadSaved();
            string refreshToken = saved == null ? "" : Get(saved, "refreshToken");
            if (refreshToken.Length == 0) throw new MangaDexRelayException(CodeSignInRequired, 0, 0);

            MangaDexHttpResult response = Send("POST", TokenUrl, null, Form(
                "grant_type", "refresh_token",
                "refresh_token", refreshToken,
                "client_id", Get(saved, "clientId"),
                "client_secret", Get(saved, "clientSecret")));
            if (response.Status == 400 || response.Status == 401)
            {
                ForgetSession();
                throw new MangaDexRelayException(CodeSignInRequired, response.Status, 0);
            }
            if (response.Status < 200 || response.Status > 299) throw ErrorFor(response);

            Dictionary<string, object> reply = ParseObject(response.Body);
            string newAccess = Str(reply, "access_token");
            if (newAccess.Length == 0) throw new MangaDexRelayException(CodeBadResponse, response.Status, 0);
            // The sign-in service may hand out a replacement refresh token; keep the newest one.
            string newRefresh = Str(reply, "refresh_token");
            if (newRefresh.Length > 0 && !string.Equals(newRefresh, refreshToken, StringComparison.Ordinal))
            {
                saved["refreshToken"] = newRefresh;
                Save(saved);
            }
            RememberAccessToken(newAccess, Int(reply, "expires_in", DefaultTokenLifetimeSeconds));
            return newAccess;
        }

        /// <summary>Sends one request, keeping a small gap after the previous one.</summary>
        private MangaDexHttpResult Send(string method, string url, string bearerToken, string formBody)
        {
            // The token and the sign-in details never leave for an address that is not MangaDex's.
            if (!ShouldSendAuth(url))
            {
                throw new MangaDexRelayException(CodeBadResponse, 0, 0);
            }
            if (lastRequestUtc != DateTime.MinValue)
            {
                double waitMs = requestGapMs - (DateTime.UtcNow - lastRequestUtc).TotalMilliseconds;
                if (waitMs > 0) Thread.Sleep((int)Math.Ceiling(waitMs));
            }
            lastRequestUtc = DateTime.UtcNow;

            MangaDexHttpResult response;
            try
            {
                response = transport(method, url, bearerToken, formBody);
            }
            catch (MangaDexRelayException)
            {
                throw;
            }
            catch (Exception)
            {
                throw new MangaDexRelayException(CodeNetwork, 0, 0);
            }
            if (response == null) throw new MangaDexRelayException(CodeNetwork, 0, 0);
            return response;
        }

        /// <summary>A 429 is reported, never retried here: MangaDex blocks apps that keep asking.</summary>
        private static MangaDexRelayException ErrorFor(MangaDexHttpResult response)
        {
            return ErrorFor(response, null);
        }

        private static MangaDexRelayException ErrorFor(MangaDexHttpResult response, string step)
        {
            string normalizedStep = NormalizeUpstreamStep(step);
            if (response.Status != 429)
            {
                string detail = normalizedStep != null ? ExtractUpstreamDetail(response.Body) : null;
                return new MangaDexRelayException(CodeServerError, response.Status, 0, detail, normalizedStep);
            }
            long retryAt;
            if (!long.TryParse((response.RetryAfter ?? "").Trim(), NumberStyles.None, CultureInfo.InvariantCulture, out retryAt))
            {
                retryAt = 0;
            }
            return new MangaDexRelayException(CodeRateLimited, 429, retryAt, null, normalizedStep);
        }

        private void RememberAccessToken(string token, int expiresInSeconds)
        {
            accessToken = token;
            accessTokenExpiresUtc = DateTime.UtcNow.AddSeconds(Math.Max(0, expiresInSeconds));
        }

        /// <summary>Ends the session but keeps the client id and secret, so signing in again is short.</summary>
        private void ForgetSession()
        {
            accessToken = "";
            accessTokenExpiresUtc = DateTime.MinValue;
            Dictionary<string, string> saved = LoadSaved();
            if (saved == null) return;
            saved.Remove("refreshToken");
            Save(saved);
        }

        // ---- Reading MangaDex's replies -----------------------------------------------------------

        private Dictionary<string, object> ParseTitle(object element)
        {
            Dictionary<string, object> item = element as Dictionary<string, object>;
            if (item == null) return null;
            string id = NormalizeId(Str(item, "id"));
            if (id == null) return null;

            Dictionary<string, object> attributes = Obj(item, "attributes");
            Dictionary<string, object> titles = attributes == null ? null : Obj(attributes, "title");
            string title = titles == null ? "" : Str(titles, "en");
            if (title.Length == 0 && titles != null)
            {
                foreach (object value in titles.Values)
                {
                    string text = value as string;
                    if (!string.IsNullOrEmpty(text))
                    {
                        title = text;
                        break;
                    }
                }
            }

            object coverFileName = null;
            foreach (object rel in List(item, "relationships"))
            {
                Dictionary<string, object> relationship = rel as Dictionary<string, object>;
                if (relationship == null || Str(relationship, "type") != CoverArt) continue;
                Dictionary<string, object> coverAttributes = Obj(relationship, "attributes");
                string fileName = coverAttributes == null ? "" : Str(coverAttributes, "fileName");
                if (fileName.Length > 0) coverFileName = fileName;
                break;
            }

            List<object> languages = new List<object>();
            if (attributes != null)
            {
                foreach (object language in List(attributes, "availableTranslatedLanguages"))
                {
                    string code = language as string;
                    if (code != null) languages.Add(code);
                }
            }

            string rating = attributes == null ? "" : Str(attributes, "contentRating");
            Dictionary<string, object> result = new Dictionary<string, object>();
            result["id"] = id;
            result["title"] = title;
            result["coverFileName"] = coverFileName;
            result["contentRating"] = rating.Length > 0 ? (object)rating : null;
            result["languages"] = languages;
            return result;
        }

        private Dictionary<string, object> ParseObject(string body)
        {
            return ParseObject(body, null);
        }

        private Dictionary<string, object> ParseObject(string body, string step)
        {
            Dictionary<string, object> parsed = null;
            try
            {
                parsed = serializer.DeserializeObject(body ?? "") as Dictionary<string, object>;
            }
            catch (Exception)
            {
                parsed = null;
            }
            if (parsed == null) throw new MangaDexRelayException(CodeBadResponse, 0, 0, null, NormalizeUpstreamStep(step));
            return parsed;
        }

        private static string Str(Dictionary<string, object> source, string key)
        {
            object value;
            if (source == null || !source.TryGetValue(key, out value)) return "";
            string text = value as string;
            return text ?? "";
        }

        private static int Int(Dictionary<string, object> source, string key, int fallback)
        {
            object value;
            if (source == null || !source.TryGetValue(key, out value) || value == null) return fallback;
            try
            {
                if (value is int) return (int)value;
                if (value is long) return (int)Math.Min(int.MaxValue, Math.Max(int.MinValue, (long)value));
                if (value is decimal || value is double) return Convert.ToInt32(value, CultureInfo.InvariantCulture);
            }
            catch (Exception)
            {
                return fallback;
            }
            return fallback;
        }

        private static Dictionary<string, object> Obj(Dictionary<string, object> source, string key)
        {
            object value;
            if (source == null || !source.TryGetValue(key, out value)) return null;
            return value as Dictionary<string, object>;
        }

        private static List<object> List(Dictionary<string, object> source, string key)
        {
            List<object> result = new List<object>();
            object value;
            if (source == null || !source.TryGetValue(key, out value)) return result;
            System.Collections.IEnumerable items = value as System.Collections.IEnumerable;
            if (items == null || value is string || value is Dictionary<string, object>) return result;
            foreach (object item in items) result.Add(item);
            return result;
        }

        private static string Get(Dictionary<string, string> source, string key)
        {
            string value;
            return source != null && source.TryGetValue(key, out value) && value != null ? value : "";
        }

        /// <summary>One query piece with the name and value percent-encoded, square brackets included.</summary>
        private static string Param(string name, string value)
        {
            return Uri.EscapeDataString(name) + "=" + Uri.EscapeDataString(value);
        }

        private static string Form(params string[] pairs)
        {
            StringBuilder form = new StringBuilder();
            for (int i = 0; i + 1 < pairs.Length; i += 2)
            {
                if (form.Length > 0) form.Append('&');
                form.Append(Uri.EscapeDataString(pairs[i])).Append('=').Append(Uri.EscapeDataString(pairs[i + 1]));
            }
            return form.ToString();
        }

        /// <summary>
        /// Turns anything that went wrong into a short code for the web UI. The server's own text and
        /// the exception text are never passed on, so nothing private can reach the screen or a log.
        /// </summary>
        private static Dictionary<string, object> Failure(Exception error)
        {
            return Failure(error, null);
        }

        private static Dictionary<string, object> Failure(Exception error, Exception cause)
        {
            MangaDexRelayException known = error as MangaDexRelayException;
            Dictionary<string, object> result = new Dictionary<string, object>();
            result["ok"] = false;
            result["code"] = known != null ? known.Code : CodeBadResponse;
            if (known != null && known.UpstreamStatus > 0) result["upstreamStatus"] = known.UpstreamStatus;
            if (known != null && known.RetryAtEpochSeconds > 0) result["retryAt"] = known.RetryAtEpochSeconds;
            if (known != null)
            {
                string safeDetail = SanitizeUpstreamDetail(known.UpstreamDetail);
                if (!string.IsNullOrEmpty(safeDetail)) result["upstreamDetail"] = safeDetail;
                string safeStep = NormalizeUpstreamStep(known.UpstreamStep);
                if (!string.IsNullOrEmpty(safeStep)) result["upstreamStep"] = safeStep;
            }
            return result;
        }

        // ---- The saved sign-in ---------------------------------------------------------------------
        // Kept in one small file that Windows encrypts for this Windows user only (the same protection
        // browsers use for saved passwords). Copying the file to another PC or user makes it unreadable.

        private Dictionary<string, string> LoadSaved()
        {
            string text;
            try
            {
                if (!File.Exists(storePath)) return null;
                text = File.ReadAllText(storePath, Encoding.UTF8).Trim();
            }
            catch (Exception)
            {
                throw new MangaDexRelayException(CodeStoreFailed, 0, 0);
            }
            if (!text.StartsWith(StorePrefix, StringComparison.Ordinal)) return null;
            try
            {
                byte[] sealedBytes = Convert.FromBase64String(text.Substring(StorePrefix.Length));
                byte[] plain = MangaDexProtection.Unprotect(sealedBytes);
                Dictionary<string, object> parsed =
                    serializer.DeserializeObject(Encoding.UTF8.GetString(plain)) as Dictionary<string, object>;
                Array.Clear(plain, 0, plain.Length);
                if (parsed == null) return null;
                Dictionary<string, string> saved = new Dictionary<string, string>();
                foreach (string key in new string[] { "clientId", "clientSecret", "refreshToken" })
                {
                    string value = Str(parsed, key);
                    if (value.Length > 0) saved[key] = value;
                }
                // Without both client values nothing here can be used to sign in.
                if (Get(saved, "clientId").Length == 0 || Get(saved, "clientSecret").Length == 0) return null;
                return saved;
            }
            catch (Exception)
            {
                // Damaged, tampered with, or written for another Windows user: treat as signed out.
                return null;
            }
        }

        private void Save(Dictionary<string, string> saved)
        {
            try
            {
                Dictionary<string, object> plainObject = new Dictionary<string, object>();
                foreach (KeyValuePair<string, string> pair in saved) plainObject[pair.Key] = pair.Value;
                byte[] plain = Encoding.UTF8.GetBytes(serializer.Serialize(plainObject));
                byte[] sealedBytes = MangaDexProtection.Protect(plain);
                Array.Clear(plain, 0, plain.Length);

                string dir = Path.GetDirectoryName(storePath);
                if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
                string temp = storePath + ".tmp";
                File.WriteAllText(temp, StorePrefix + Convert.ToBase64String(sealedBytes), new UTF8Encoding(false));
                if (File.Exists(storePath)) File.Delete(storePath);
                File.Move(temp, storePath);
            }
            catch (Exception)
            {
                throw new MangaDexRelayException(CodeStoreFailed, 0, 0);
            }
        }

        // ---- The real network connection -----------------------------------------------------------

        /// <summary>
        /// A plain connection used for nothing else. Redirects are not followed, so the account token
        /// can never be carried to another address by one.
        /// </summary>
        public static MangaDexTransport CreateWebTransport(string userAgent)
        {
            return delegate(string method, string url, string bearerToken, string formBody)
            {
                HttpWebRequest req = (HttpWebRequest)WebRequest.Create(url);
                req.Method = method;
                req.AllowAutoRedirect = false;
                req.UserAgent = userAgent;
                req.Accept = "application/json";
                req.Timeout = 30000;
                req.ReadWriteTimeout = 60000;
                if (!string.IsNullOrEmpty(bearerToken))
                {
                    req.Headers["Authorization"] = "Bearer " + bearerToken;
                }
                if (formBody != null)
                {
                    byte[] formBytes = Encoding.UTF8.GetBytes(formBody);
                    req.ContentType = "application/x-www-form-urlencoded";
                    req.ContentLength = formBytes.Length;
                    using (Stream reqStream = req.GetRequestStream())
                    {
                        reqStream.Write(formBytes, 0, formBytes.Length);
                    }
                }

                HttpWebResponse resp;
                try
                {
                    resp = (HttpWebResponse)req.GetResponse();
                }
                catch (WebException wex)
                {
                    resp = wex.Response as HttpWebResponse;
                    if (resp == null) throw;
                }

                using (resp)
                {
                    MangaDexHttpResult result = new MangaDexHttpResult();
                    result.Status = (int)resp.StatusCode;
                    result.RetryAfter = resp.Headers["X-RateLimit-Retry-After"] ?? "";
                    using (Stream body = resp.GetResponseStream())
                    {
                        if (body != null)
                        {
                            using (StreamReader reader = new StreamReader(body, Encoding.UTF8))
                            {
                                result.Body = reader.ReadToEnd();
                            }
                        }
                    }
                    return result;
                }
            };
        }
    }

    /// <summary>
    /// Windows' own per-user data protection, called directly so the launcher needs no extra library.
    /// What Protect returns can only be opened again by the same Windows user on the same PC.
    /// </summary>
    static class MangaDexProtection
    {
        private const int UiForbidden = 0x1;

        [StructLayout(LayoutKind.Sequential)]
        private struct DataBlob
        {
            public int Size;
            public IntPtr Data;
        }

        [DllImport("crypt32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool CryptProtectData(
            ref DataBlob dataIn,
            string description,
            IntPtr optionalEntropy,
            IntPtr reserved,
            IntPtr promptStruct,
            int flags,
            out DataBlob dataOut);

        [DllImport("crypt32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool CryptUnprotectData(
            ref DataBlob dataIn,
            IntPtr description,
            IntPtr optionalEntropy,
            IntPtr reserved,
            IntPtr promptStruct,
            int flags,
            out DataBlob dataOut);

        [DllImport("kernel32.dll")]
        private static extern IntPtr LocalFree(IntPtr memory);

        public static byte[] Protect(byte[] plain)
        {
            return Transform(plain, true);
        }

        public static byte[] Unprotect(byte[] sealedBytes)
        {
            return Transform(sealedBytes, false);
        }

        private static byte[] Transform(byte[] input, bool protect)
        {
            if (input == null || input.Length == 0) throw new ArgumentException("Nothing to transform.");
            DataBlob blobIn = new DataBlob();
            DataBlob blobOut = new DataBlob();
            GCHandle pinned = GCHandle.Alloc(input, GCHandleType.Pinned);
            try
            {
                blobIn.Size = input.Length;
                blobIn.Data = pinned.AddrOfPinnedObject();
                bool ok = protect
                    ? CryptProtectData(ref blobIn, null, IntPtr.Zero, IntPtr.Zero, IntPtr.Zero, UiForbidden, out blobOut)
                    : CryptUnprotectData(ref blobIn, IntPtr.Zero, IntPtr.Zero, IntPtr.Zero, IntPtr.Zero, UiForbidden, out blobOut);
                if (!ok || blobOut.Data == IntPtr.Zero)
                {
                    throw new CryptographicException("Windows could not " + (protect ? "protect" : "open") + " the data.");
                }
                byte[] output = new byte[blobOut.Size];
                Marshal.Copy(blobOut.Data, output, 0, blobOut.Size);
                return output;
            }
            finally
            {
                pinned.Free();
                if (blobOut.Data != IntPtr.Zero)
                {
                    LocalFree(blobOut.Data);
                }
            }
        }
    }

    // Placed inside the test-extracted region so MangaDexRelayTests.cs can test SimilarWorksService offline.
    delegate string SimilarHttpTransport(string method, string url, string jsonBody);
    delegate DateTime SimilarClock();

    class SimilarWorksService
    {
        private const string UserAgent = "TachiMeowmi-Desktop/1.0";
        private const int HttpTimeoutMs = 15000;
        private const int AniListRateGapMs = 700;

        public const string AniListEndpoint = "https://graphql.anilist.co";
        public const int MaxItems = 16;
        public const int MaxTagsPerItem = 8;
        public const int AniListMinTagRank = 55;
        public const int MaxSynopsisChars = 360;
        public const int MaxCacheEntries = 100;
        public static readonly TimeSpan CacheTtl = TimeSpan.FromMinutes(30);

        private const string SimFieldsFragment =
            "fragment simFields on Media { id type format status chapters averageScore isAdult " +
            "description(asHtml: false) coverImage { large medium } genres " +
            "tags { name rank isMediaSpoiler isGeneralSpoiler } " +
            "title { english romaji native } synonyms }";

        private const string AniListByIdQuery =
            "query ($id: Int) { Media(id: $id, type: MANGA, isAdult: false) { " +
            "id title { english romaji native } synonyms " +
            "relations { edges { relationType(version: 3) node { ...simFields } } } " +
            "recommendations(sort: RATING_DESC, perPage: 16) { nodes { rating mediaRecommendation { ...simFields } } } " +
            "} } " + SimFieldsFragment;

        private const string AniListSearchQuery =
            "query ($search: String) { Page(page: 1, perPage: 5) { " +
            "media(search: $search, type: MANGA, isAdult: false, sort: SEARCH_MATCH) { " +
            "id title { english romaji native } synonyms " +
            "relations { edges { relationType(version: 3) node { ...simFields } } } " +
            "recommendations(sort: RATING_DESC, perPage: 16) { nodes { rating mediaRecommendation { ...simFields } } } " +
            "} } } " + SimFieldsFragment;

        private static readonly Regex HtmlLineBreakRegex =
            new Regex(@"<\s*(?:br\s*/?|/\s*p|/\s*div)\s*>", RegexOptions.IgnoreCase | RegexOptions.Compiled);
        private static readonly Regex HtmlTagRegex =
            new Regex(@"<[^>]+>", RegexOptions.Compiled);
        private static readonly Regex WhitespaceCollapseRegex =
            new Regex(@"\s+", RegexOptions.Compiled);
        private static readonly Regex DigitRunRegex =
            new Regex(@"\d+", RegexOptions.Compiled);

        private static readonly object HostRateLock = new object();
        private static DateTime nextAllowedAniListUtc = DateTime.MinValue;

        private class CacheEntry
        {
            public DateTime CachedUtc;
            public bool Found;
            public List<object> Items;
        }

        private class RankedTag
        {
            public string Name;
            public int Score;
            public int Index;
        }

        private readonly object cacheLock = new object();
        private readonly Dictionary<string, CacheEntry> cache =
            new Dictionary<string, CacheEntry>(StringComparer.Ordinal);
        private readonly SimilarHttpTransport transport;
        private readonly bool skipRateLimit;
        private readonly SimilarClock clock;
        private readonly JavaScriptSerializer serializer = new JavaScriptSerializer();

        public SimilarWorksService()
            : this(null, false, null)
        {
        }

        public SimilarWorksService(SimilarHttpTransport transport, bool skipRateLimit)
            : this(transport, skipRateLimit, null)
        {
        }

        public SimilarWorksService(SimilarHttpTransport transport, bool skipRateLimit, SimilarClock clock)
        {
            this.transport = transport;
            this.skipRateLimit = skipRateLimit;
            this.clock = clock;
            this.serializer.MaxJsonLength = 8 * 1024 * 1024;
        }

        private DateTime NowUtc()
        {
            return clock != null ? clock() : DateTime.UtcNow;
        }

        public static string NormalizeTitleForMatch(string title)
        {
            if (string.IsNullOrWhiteSpace(title)) return "";
            string s = title.Replace('\u00D7', 'x')
                            .Replace("'", "")
                            .Replace("\u2019", "")
                            .Replace("\u2018", "")
                            .ToLowerInvariant();
            StringBuilder sb = new StringBuilder(s.Length);
            bool prevSpace = true;
            for (int i = 0; i < s.Length; i++)
            {
                char c = s[i];
                if (char.IsLetterOrDigit(c))
                {
                    sb.Append(c);
                    prevSpace = false;
                }
                else
                {
                    if (!prevSpace)
                    {
                        sb.Append(' ');
                        prevSpace = true;
                    }
                }
            }
            return sb.ToString().Trim();
        }

        private static List<string> ExtractDigitTokens(string normalized)
        {
            List<string> digits = new List<string>();
            if (string.IsNullOrEmpty(normalized)) return digits;
            MatchCollection matches = DigitRunRegex.Matches(normalized);
            for (int i = 0; i < matches.Count; i++)
            {
                digits.Add(matches[i].Value);
            }
            return digits;
        }

        private static int LevenshteinDistance(string a, string b)
        {
            int n = a.Length;
            int m = b.Length;
            if (n == 0) return m;
            if (m == 0) return n;

            int[] prev = new int[m + 1];
            int[] curr = new int[m + 1];
            for (int j = 0; j <= m; j++) prev[j] = j;

            for (int i = 1; i <= n; i++)
            {
                curr[0] = i;
                char ca = a[i - 1];
                for (int j = 1; j <= m; j++)
                {
                    int cost = (ca == b[j - 1]) ? 0 : 1;
                    int del = prev[j] + 1;
                    int ins = curr[j - 1] + 1;
                    int sub = prev[j - 1] + cost;
                    int best = del < ins ? del : ins;
                    if (sub < best) best = sub;
                    curr[j] = best;
                }
                int[] swap = prev;
                prev = curr;
                curr = swap;
            }
            return prev[m];
        }

        public static bool IsStrictTitleMatch(string queryTitle, string candidateTitle, out double score)
        {
            score = 0.0;
            string na = NormalizeTitleForMatch(queryTitle);
            string nb = NormalizeTitleForMatch(candidateTitle);
            if (na.Length == 0 || nb.Length == 0)
            {
                return false;
            }
            if (string.Equals(na, nb, StringComparison.Ordinal))
            {
                score = 1.0;
                return true;
            }

            string compactA = na.Replace(" ", "");
            string compactB = nb.Replace(" ", "");
            if (compactA.Length > 0 && string.Equals(compactA, compactB, StringComparison.Ordinal))
            {
                score = 0.98;
                return true;
            }

            int maxLen = Math.Max(na.Length, nb.Length);
            double levSim = 1.0 - ((double)LevenshteinDistance(na, nb) / (double)maxLen);

            List<string> digitsA = ExtractDigitTokens(na);
            List<string> digitsB = ExtractDigitTokens(nb);
            if (digitsA.Count != digitsB.Count)
            {
                score = Math.Max(0.0, 0.4 * levSim);
                return false;
            }
            for (int i = 0; i < digitsA.Count; i++)
            {
                if (!string.Equals(digitsA[i], digitsB[i], StringComparison.Ordinal))
                {
                    score = Math.Max(0.0, 0.4 * levSim);
                    return false;
                }
            }

            string[] tokensA = na.Split(new char[] { ' ' }, StringSplitOptions.RemoveEmptyEntries);
            string[] tokensB = nb.Split(new char[] { ' ' }, StringSplitOptions.RemoveEmptyEntries);
            Dictionary<string, int> countsB = new Dictionary<string, int>(StringComparer.Ordinal);
            for (int i = 0; i < tokensB.Length; i++)
            {
                int c;
                countsB[tokensB[i]] = countsB.TryGetValue(tokensB[i], out c) ? (c + 1) : 1;
            }
            int common = 0;
            for (int i = 0; i < tokensA.Length; i++)
            {
                int c;
                if (countsB.TryGetValue(tokensA[i], out c) && c > 0)
                {
                    common++;
                    countsB[tokensA[i]] = c - 1;
                }
            }
            double dice = (tokensA.Length + tokensB.Length) > 0
                ? (2.0 * common) / (double)(tokensA.Length + tokensB.Length)
                : 0.0;

            score = (0.5 * levSim) + (0.5 * dice);
            if ((levSim >= 0.85 && dice >= 0.80) || (levSim >= 0.90 && tokensA.Length == tokensB.Length))
            {
                return true;
            }
            return false;
        }

        public static string CleanSynopsis(string raw)
        {
            if (string.IsNullOrWhiteSpace(raw)) return null;

            string text = raw.Replace("\r\n", " ").Replace("\r", " ").Replace("\n", " ");
            text = HtmlLineBreakRegex.Replace(text, " ");
            text = HtmlTagRegex.Replace(text, "");
            text = WebUtility.HtmlDecode(text);
            text = text.Replace('\u00A0', ' ');
            text = WhitespaceCollapseRegex.Replace(text, " ").Trim();

            if (text.Length == 0) return null;
            if (text.Length <= MaxSynopsisChars) return text;

            int cut = MaxSynopsisChars - 3;
            int lastSpace = text.LastIndexOf(' ', cut);
            if (lastSpace >= cut - 60 && lastSpace > 0)
            {
                cut = lastSpace;
            }
            return text.Substring(0, cut).TrimEnd() + "...";
        }

        public static string MapRelationLabel(string relationType)
        {
            if (string.IsNullOrWhiteSpace(relationType)) return "Related";
            string key = relationType.Trim().ToUpperInvariant();
            if (key == "PREQUEL") return "Prequel";
            if (key == "SEQUEL") return "Sequel";
            if (key == "SPIN_OFF") return "Spin-off";
            if (key == "SIDE_STORY") return "Side story";
            if (key == "ALTERNATIVE") return "Alternative";
            if (key == "PARENT") return "Parent story";
            if (key == "SUMMARY") return "Summary";
            return "Related";
        }

        public static List<string> ExtractTags(Dictionary<string, object> media)
        {
            List<string> result = new List<string>();
            if (media == null) return result;
            HashSet<string> seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

            object genresObj;
            if (media.TryGetValue("genres", out genresObj) && genresObj is System.Collections.IEnumerable &&
                !(genresObj is string) && !(genresObj is Dictionary<string, object>))
            {
                foreach (object g in (System.Collections.IEnumerable)genresObj)
                {
                    string gs = g as string;
                    if (string.IsNullOrWhiteSpace(gs)) continue;
                    string cleaned = WhitespaceCollapseRegex.Replace(gs.Trim(), " ");
                    if (cleaned.Length > 0 && seen.Add(cleaned))
                    {
                        result.Add(cleaned);
                        if (result.Count >= MaxTagsPerItem) return result;
                    }
                }
            }

            List<RankedTag> ranked = new List<RankedTag>();
            object tagsObj;
            if (media.TryGetValue("tags", out tagsObj) && tagsObj is System.Collections.IEnumerable &&
                !(tagsObj is string) && !(tagsObj is Dictionary<string, object>))
            {
                int idx = 0;
                foreach (object tObj in (System.Collections.IEnumerable)tagsObj)
                {
                    Dictionary<string, object> tag = tObj as Dictionary<string, object>;
                    if (tag == null) continue;
                    if (GetDictBool(tag, "isMediaSpoiler") || GetDictBool(tag, "isGeneralSpoiler")) continue;
                    int rank = GetDictInt(tag, "rank", 0);
                    if (rank < AniListMinTagRank) continue;
                    string name = GetDictString(tag, "name").Trim();
                    if (name.Length == 0) continue;
                    name = WhitespaceCollapseRegex.Replace(name, " ");
                    RankedTag rt = new RankedTag();
                    rt.Name = name;
                    rt.Score = rank;
                    rt.Index = idx++;
                    ranked.Add(rt);
                }
            }

            ranked.Sort(delegate(RankedTag a, RankedTag b)
            {
                int cmp = b.Score.CompareTo(a.Score);
                return cmp != 0 ? cmp : a.Index.CompareTo(b.Index);
            });

            for (int i = 0; i < ranked.Count; i++)
            {
                if (seen.Add(ranked[i].Name))
                {
                    result.Add(ranked[i].Name);
                    if (result.Count >= MaxTagsPerItem) break;
                }
            }
            return result;
        }

        private static string ExtractPreferredTitle(Dictionary<string, object> media)
        {
            if (media == null) return "";
            object titleObj;
            if (!media.TryGetValue("title", out titleObj) || !(titleObj is Dictionary<string, object>)) return "";
            Dictionary<string, object> t = (Dictionary<string, object>)titleObj;
            string en = GetDictString(t, "english").Trim();
            if (en.Length > 0) return en;
            string ro = GetDictString(t, "romaji").Trim();
            if (ro.Length > 0) return ro;
            return GetDictString(t, "native").Trim();
        }

        private static List<string> ExtractCandidateTitles(Dictionary<string, object> media)
        {
            List<string> titles = new List<string>();
            if (media == null) return titles;
            object titleObj;
            if (media.TryGetValue("title", out titleObj) && titleObj is Dictionary<string, object>)
            {
                Dictionary<string, object> t = (Dictionary<string, object>)titleObj;
                AddIfNonEmpty(titles, GetDictString(t, "english"));
                AddIfNonEmpty(titles, GetDictString(t, "romaji"));
                AddIfNonEmpty(titles, GetDictString(t, "native"));
            }
            object synObj;
            if (media.TryGetValue("synonyms", out synObj) && synObj is System.Collections.IEnumerable &&
                !(synObj is string) && !(synObj is Dictionary<string, object>))
            {
                foreach (object s in (System.Collections.IEnumerable)synObj)
                {
                    AddIfNonEmpty(titles, s != null ? Convert.ToString(s) : "");
                }
            }
            return titles;
        }

        private static List<object> ExtractSynonyms(Dictionary<string, object> media)
        {
            List<object> list = new List<object>();
            if (media == null) return list;
            object synObj;
            if (!media.TryGetValue("synonyms", out synObj) || !(synObj is System.Collections.IEnumerable) ||
                synObj is string || synObj is Dictionary<string, object>)
            {
                return list;
            }
            HashSet<string> seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (object s in (System.Collections.IEnumerable)synObj)
            {
                if (s == null) continue;
                string trimmed = Convert.ToString(s).Trim();
                if (trimmed.Length > 0 && seen.Add(trimmed))
                {
                    list.Add(trimmed);
                }
            }
            return list;
        }

        private static string ExtractCoverUrl(Dictionary<string, object> media)
        {
            if (media == null) return null;
            object covObj;
            if (!media.TryGetValue("coverImage", out covObj) || !(covObj is Dictionary<string, object>)) return null;
            Dictionary<string, object> cov = (Dictionary<string, object>)covObj;
            string large = GetDictString(cov, "large").Trim();
            if (large.Length > 0) return large;
            string medium = GetDictString(cov, "medium").Trim();
            if (medium.Length > 0) return medium;
            return null;
        }

        private static Dictionary<string, object> ParseMediaItem(Dictionary<string, object> node, string relation, int seedId)
        {
            if (node == null) return null;
            int id = GetDictInt(node, "id", 0);
            if (id <= 0) return null;
            if (seedId > 0 && id == seedId) return null;

            string type = GetDictString(node, "type").Trim().ToUpperInvariant();
            if (type != "MANGA") return null;
            if (GetDictBool(node, "isAdult")) return null;

            string title = ExtractPreferredTitle(node);
            if (title.Length == 0) return null;

            int averageScore = GetDictInt(node, "averageScore", 0);
            int chapters = GetDictInt(node, "chapters", 0);
            string status = GetDictString(node, "status").Trim();
            string format = GetDictString(node, "format").Trim();
            string synopsis = CleanSynopsis(GetDictString(node, "description"));
            List<string> tags = ExtractTags(node);
            List<object> tagObjects = new List<object>(tags.Count);
            for (int i = 0; i < tags.Count; i++) tagObjects.Add(tags[i]);

            Dictionary<string, object> item = new Dictionary<string, object>();
            item["anilistId"] = id;
            item["title"] = title;
            item["synonyms"] = ExtractSynonyms(node);
            item["coverUrl"] = ExtractCoverUrl(node);
            item["averageScore"] = averageScore > 0 ? (object)averageScore : null;
            item["chapters"] = chapters > 0 ? (object)chapters : null;
            item["status"] = status.Length > 0 ? status : null;
            item["format"] = format.Length > 0 ? format : null;
            item["relation"] = relation;
            item["synopsis"] = synopsis;
            item["tags"] = tagObjects;
            return item;
        }

        public static List<object> ExtractItemsFromSeed(Dictionary<string, object> seedMedia)
        {
            List<object> items = new List<object>();
            if (seedMedia == null) return items;

            int seedId = GetDictInt(seedMedia, "id", 0);
            HashSet<int> seenIds = new HashSet<int>();
            if (seedId > 0) seenIds.Add(seedId);

            // Relations first so explicit labels (Sequel, Spin-off, etc.) win over generic "Similar"
            object relObj;
            if (seedMedia.TryGetValue("relations", out relObj) && relObj is Dictionary<string, object>)
            {
                Dictionary<string, object> rel = (Dictionary<string, object>)relObj;
                object edgesObj;
                if (rel.TryGetValue("edges", out edgesObj) && edgesObj is System.Collections.IEnumerable &&
                    !(edgesObj is string) && !(edgesObj is Dictionary<string, object>))
                {
                    foreach (object edgeObj in (System.Collections.IEnumerable)edgesObj)
                    {
                        if (items.Count >= MaxItems) break;
                        Dictionary<string, object> edge = edgeObj as Dictionary<string, object>;
                        if (edge == null) continue;
                        Dictionary<string, object> node = edge.ContainsKey("node")
                            ? edge["node"] as Dictionary<string, object> : null;
                        if (node == null) continue;
                        int nodeId = GetDictInt(node, "id", 0);
                        if (nodeId <= 0 || seenIds.Contains(nodeId)) continue;
                        string relation = MapRelationLabel(GetDictString(edge, "relationType"));
                        Dictionary<string, object> item = ParseMediaItem(node, relation, seedId);
                        if (item != null)
                        {
                            seenIds.Add(nodeId);
                            items.Add(item);
                        }
                    }
                }
            }

            if (items.Count >= MaxItems) return items;

            object recObj;
            if (seedMedia.TryGetValue("recommendations", out recObj) && recObj is Dictionary<string, object>)
            {
                Dictionary<string, object> rec = (Dictionary<string, object>)recObj;
                object nodesObj;
                if (rec.TryGetValue("nodes", out nodesObj) && nodesObj is System.Collections.IEnumerable &&
                    !(nodesObj is string) && !(nodesObj is Dictionary<string, object>))
                {
                    foreach (object recNodeObj in (System.Collections.IEnumerable)nodesObj)
                    {
                        if (items.Count >= MaxItems) break;
                        Dictionary<string, object> recNode = recNodeObj as Dictionary<string, object>;
                        if (recNode == null) continue;
                        Dictionary<string, object> mediaRec = recNode.ContainsKey("mediaRecommendation")
                            ? recNode["mediaRecommendation"] as Dictionary<string, object> : null;
                        if (mediaRec == null) continue;
                        int nodeId = GetDictInt(mediaRec, "id", 0);
                        if (nodeId <= 0 || seenIds.Contains(nodeId)) continue;
                        Dictionary<string, object> item = ParseMediaItem(mediaRec, "Similar", seedId);
                        if (item != null)
                        {
                            seenIds.Add(nodeId);
                            items.Add(item);
                        }
                    }
                }
            }

            return items;
        }

        public static Dictionary<string, object> SelectBestSearchMatch(string queryTitle, System.Collections.IEnumerable mediaList)
        {
            if (string.IsNullOrWhiteSpace(queryTitle) || mediaList == null) return null;
            double bestScore = -1.0;
            Dictionary<string, object> bestMedia = null;
            foreach (object obj in mediaList)
            {
                Dictionary<string, object> media = obj as Dictionary<string, object>;
                if (media == null) continue;
                List<string> candidates = ExtractCandidateTitles(media);
                double mediaBest = -1.0;
                for (int i = 0; i < candidates.Count; i++)
                {
                    double score;
                    if (IsStrictTitleMatch(queryTitle, candidates[i], out score) && score > mediaBest)
                    {
                        mediaBest = score;
                    }
                }
                if (mediaBest > bestScore)
                {
                    bestScore = mediaBest;
                    bestMedia = media;
                }
            }
            return bestMedia;
        }

        public Dictionary<string, object> Lookup(string title, int anilistId)
        {
            string cleanTitle = (title ?? "").Trim();
            if (anilistId <= 0 && cleanTitle.Length == 0)
            {
                Dictionary<string, object> bad = new Dictionary<string, object>();
                bad["ok"] = false;
                bad["error"] = "Expected 'title' or 'anilistId'.";
                return bad;
            }

            string cacheKey;
            if (anilistId > 0)
            {
                cacheKey = "id:" + anilistId.ToString(CultureInfo.InvariantCulture);
            }
            else
            {
                string norm = NormalizeTitleForMatch(cleanTitle);
                cacheKey = "title:" + (norm.Length > 0 ? norm : cleanTitle.ToLowerInvariant());
            }

            DateTime now = NowUtc();
            lock (cacheLock)
            {
                CacheEntry cached;
                if (cache.TryGetValue(cacheKey, out cached))
                {
                    if ((now - cached.CachedUtc) < CacheTtl)
                    {
                        return BuildSuccess(cached.Found, cached.Items);
                    }
                    cache.Remove(cacheKey);
                }
            }

            try
            {
                Dictionary<string, object> vars = new Dictionary<string, object>();
                Dictionary<string, object> reqBody = new Dictionary<string, object>();
                if (anilistId > 0)
                {
                    vars["id"] = anilistId;
                    reqBody["query"] = AniListByIdQuery;
                }
                else
                {
                    vars["search"] = cleanTitle;
                    reqBody["query"] = AniListSearchQuery;
                }
                reqBody["variables"] = vars;

                Dictionary<string, object> root = HttpPostJson(AniListEndpoint, reqBody);
                Dictionary<string, object> data = root != null && root.ContainsKey("data")
                    ? root["data"] as Dictionary<string, object> : null;
                Dictionary<string, object> seed = null;

                if (data != null)
                {
                    if (anilistId > 0)
                    {
                        seed = data.ContainsKey("Media") ? data["Media"] as Dictionary<string, object> : null;
                    }
                    else
                    {
                        Dictionary<string, object> page = data.ContainsKey("Page")
                            ? data["Page"] as Dictionary<string, object> : null;
                        if (page != null && page.ContainsKey("media") && page["media"] is System.Collections.IEnumerable)
                        {
                            seed = SelectBestSearchMatch(cleanTitle, (System.Collections.IEnumerable)page["media"]);
                        }
                    }
                }

                bool found = seed != null;
                List<object> items = found ? ExtractItemsFromSeed(seed) : new List<object>();

                CacheStore(cacheKey, NowUtc(), found, items);
                return BuildSuccess(found, items);
            }
            catch (WebException ex)
            {
                HttpWebResponse hresp = ex.Response as HttpWebResponse;
                if (hresp != null && hresp.StatusCode == HttpStatusCode.NotFound)
                {
                    List<object> empty = new List<object>();
                    CacheStore(cacheKey, NowUtc(), false, empty);
                    return BuildSuccess(false, empty);
                }
                Dictionary<string, object> err = new Dictionary<string, object>();
                err["ok"] = false;
                err["error"] = "AniList similar lookup failed: " + ex.Message;
                return err;
            }
            catch (Exception ex)
            {
                Dictionary<string, object> err = new Dictionary<string, object>();
                err["ok"] = false;
                err["error"] = "AniList similar lookup failed: " + ex.Message;
                return err;
            }
        }

        private void CacheStore(string key, DateTime cachedUtc, bool found, List<object> items)
        {
            lock (cacheLock)
            {
                if (cache.Count >= MaxCacheEntries && !cache.ContainsKey(key))
                {
                    List<string> expired = new List<string>();
                    string oldestKey = null;
                    DateTime oldestTime = DateTime.MaxValue;
                    foreach (KeyValuePair<string, CacheEntry> kv in cache)
                    {
                        if ((cachedUtc - kv.Value.CachedUtc) >= CacheTtl)
                        {
                            expired.Add(kv.Key);
                        }
                        else if (kv.Value.CachedUtc < oldestTime)
                        {
                            oldestTime = kv.Value.CachedUtc;
                            oldestKey = kv.Key;
                        }
                    }
                    for (int i = 0; i < expired.Count; i++)
                    {
                        cache.Remove(expired[i]);
                    }
                    if (cache.Count >= MaxCacheEntries && oldestKey != null)
                    {
                        cache.Remove(oldestKey);
                    }
                }
                CacheEntry entry = new CacheEntry();
                entry.CachedUtc = cachedUtc;
                entry.Found = found;
                entry.Items = new List<object>(items);
                cache[key] = entry;
            }
        }

        private static Dictionary<string, object> BuildSuccess(bool found, List<object> items)
        {
            Dictionary<string, object> payload = new Dictionary<string, object>();
            payload["ok"] = true;
            payload["found"] = found;
            payload["items"] = items != null ? new List<object>(items) : new List<object>();
            return payload;
        }

        private void WaitForAniListRateLimit()
        {
            if (skipRateLimit) return;
            int waitMs = 0;
            lock (HostRateLock)
            {
                DateTime now = DateTime.UtcNow;
                if (nextAllowedAniListUtc <= now)
                {
                    nextAllowedAniListUtc = now.AddMilliseconds(AniListRateGapMs);
                }
                else
                {
                    waitMs = (int)Math.Ceiling((nextAllowedAniListUtc - now).TotalMilliseconds);
                    nextAllowedAniListUtc = nextAllowedAniListUtc.AddMilliseconds(AniListRateGapMs);
                }
            }
            if (waitMs > 0) Thread.Sleep(waitMs);
        }

        private Dictionary<string, object> HttpPostJson(string url, object bodyObj)
        {
            string jsonBody = serializer.Serialize(bodyObj);
            string raw;
            if (transport != null)
            {
                raw = transport("POST", url, jsonBody);
            }
            else
            {
                WaitForAniListRateLimit();
                HttpWebRequest req = (HttpWebRequest)WebRequest.Create(url);
                req.Method = "POST";
                req.UserAgent = UserAgent;
                req.Accept = "application/json";
                req.ContentType = "application/json; charset=utf-8";
                req.CookieContainer = null;
                req.Timeout = HttpTimeoutMs;
                req.ReadWriteTimeout = HttpTimeoutMs;
                byte[] payload = Encoding.UTF8.GetBytes(jsonBody);
                req.ContentLength = payload.Length;
                using (Stream reqStream = req.GetRequestStream())
                {
                    reqStream.Write(payload, 0, payload.Length);
                }
                using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
                using (StreamReader sr = new StreamReader(resp.GetResponseStream(), Encoding.UTF8))
                {
                    raw = sr.ReadToEnd();
                }
            }
            if (string.IsNullOrWhiteSpace(raw)) return null;
            return serializer.Deserialize<Dictionary<string, object>>(raw);
        }

        private static void AddIfNonEmpty(List<string> list, string val)
        {
            if (!string.IsNullOrWhiteSpace(val)) list.Add(val.Trim());
        }

        private static string GetDictString(Dictionary<string, object> dict, string key)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return "";
            return Convert.ToString(dict[key]) ?? "";
        }

        private static bool GetDictBool(Dictionary<string, object> dict, string key)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return false;
            object val = dict[key];
            if (val is bool) return (bool)val;
            bool parsed;
            return bool.TryParse(Convert.ToString(val, CultureInfo.InvariantCulture), out parsed) && parsed;
        }

        private static int GetDictInt(Dictionary<string, object> dict, string key, int defaultValue)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return defaultValue;
            object val = dict[key];
            try
            {
                if (val is int) return (int)val;
                if (val is long)
                {
                    long lv = (long)val;
                    if (lv > int.MaxValue) return int.MaxValue;
                    if (lv < int.MinValue) return int.MinValue;
                    return (int)lv;
                }
                if (val is decimal) return (int)Math.Round((decimal)val);
                if (val is double) return (int)Math.Round((double)val);
                int parsed;
                if (int.TryParse(Convert.ToString(val, CultureInfo.InvariantCulture), NumberStyles.Integer, CultureInfo.InvariantCulture, out parsed))
                {
                    return parsed;
                }
            }
            catch { }
            return defaultValue;
        }
    }
    // </mangadex-follows>

    delegate string ReviewScoreHttpTransport(string method, string url, string jsonBody);
    delegate DateTime ReviewScoreClock();

    class ReviewScoreService
    {
        private const string UserAgent = "TachiMeowmi-Desktop/1.0";
        private const int HttpTimeoutMs = 5000;
        private const int AniListRateGapMs = 700;
        private const int MangaUpdatesRateGapMs = 800;
        private const int JikanRateGapMs = 1200;
        private const int MangaDexRateGapMs = 250;
        private const int MaxRetryAfterSeconds = 2;

        public const string AniListEndpoint = "https://graphql.anilist.co";
        public const string MangaDexApiBase = "https://api.mangadex.org";
        public const int MaxReviewChars = 260;
        public const int MaxCacheEntries = 500;
        public const int SchemaVersion = 2;
        public const int CircuitBreakerThreshold = 2;
        public static readonly TimeSpan CircuitBreakerCooldown = TimeSpan.FromMinutes(5);
        public static readonly TimeSpan PartialCacheTtl = TimeSpan.FromHours(24);
        public static readonly TimeSpan CacheTtl = TimeSpan.FromDays(7);

        private static readonly DateTime UnixEpochUtc = new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc);

        private const string AniListBaseFields =
            "id idMal averageScore meanScore popularity siteUrl title { english romaji native } synonyms";
        private const string AniListReviewField =
            "reviews(sort: RATING_DESC, perPage: 1) { nodes { id summary body(asHtml: false) score rating user { name } siteUrl } }";

        private static readonly Regex RawUuidRegex =
            new Regex(@"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$", RegexOptions.Compiled);
        private static readonly Regex MangaDexUrlUuidRegex =
            new Regex(@"/(?:title|manga)/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})(?:/|$|\?|#)", RegexOptions.IgnoreCase | RegexOptions.Compiled);
        private static readonly Regex AniListSpoilerRegex =
            new Regex(@"~![\s\S]*?!~", RegexOptions.Compiled);
        private static readonly Regex HtmlLineBreakRegex =
            new Regex(@"<\s*(?:br\s*/?|/\s*p|/\s*div)\s*>", RegexOptions.IgnoreCase | RegexOptions.Compiled);
        private static readonly Regex HtmlTagRegex =
            new Regex(@"<[^>]+>", RegexOptions.Compiled);
        private static readonly Regex AniListMediaEmbedRegex =
            new Regex(@"(?:img\d*|youtube|webm|video)\s*\([^)]*\)", RegexOptions.IgnoreCase | RegexOptions.Compiled);
        private static readonly Regex MarkdownLinkRegex =
            new Regex(@"\[([^\]]+)\]\([^)]+\)", RegexOptions.Compiled);
        private static readonly Regex BbCodeTagRegex =
            new Regex(@"\[/?(?:b|i|u|s|url|img|quote|spoiler|color|size|list|center|code|hr|\*)(?:=[^\]]*)?\]", RegexOptions.IgnoreCase | RegexOptions.Compiled);
        private static readonly Regex MarkdownNoiseRegex =
            new Regex(@"[*_`~]+", RegexOptions.Compiled);
        private static readonly Regex WhitespaceCollapseRegex =
            new Regex(@"\s+", RegexOptions.Compiled);

        private static readonly object HostRateLock = new object();
        private static readonly Dictionary<string, DateTime> NextAllowedUtcByHost =
            new Dictionary<string, DateTime>(StringComparer.OrdinalIgnoreCase);

        private class HostCircuitState
        {
            public int ConsecutiveFailures;
            public DateTime OpenUntilUtc;
        }

        private static readonly object CircuitBreakerLock = new object();
        private static readonly Dictionary<string, HostCircuitState> CircuitByHost =
            new Dictionary<string, HostCircuitState>(StringComparer.OrdinalIgnoreCase);

        public static void ResetCircuitBreakers()
        {
            lock (CircuitBreakerLock)
            {
                CircuitByHost.Clear();
            }
        }

        private static bool IsHostCircuitOpen(string host, DateTime nowUtc)
        {
            if (string.IsNullOrEmpty(host)) return false;
            lock (CircuitBreakerLock)
            {
                HostCircuitState state;
                if (!CircuitByHost.TryGetValue(host, out state)) return false;
                if (state.OpenUntilUtc > nowUtc) return true;
                if (state.OpenUntilUtc != DateTime.MinValue)
                {
                    state.OpenUntilUtc = DateTime.MinValue;
                    state.ConsecutiveFailures = 0;
                }
                return false;
            }
        }

        private static void RecordHostSuccess(string host)
        {
            if (string.IsNullOrEmpty(host)) return;
            lock (CircuitBreakerLock)
            {
                HostCircuitState state;
                if (CircuitByHost.TryGetValue(host, out state))
                {
                    state.ConsecutiveFailures = 0;
                    state.OpenUntilUtc = DateTime.MinValue;
                }
            }
        }

        private static void RecordHostFailure(string host, DateTime nowUtc)
        {
            if (string.IsNullOrEmpty(host)) return;
            lock (CircuitBreakerLock)
            {
                HostCircuitState state;
                if (!CircuitByHost.TryGetValue(host, out state))
                {
                    state = new HostCircuitState();
                    CircuitByHost[host] = state;
                }
                state.ConsecutiveFailures++;
                if (state.ConsecutiveFailures >= CircuitBreakerThreshold)
                {
                    state.OpenUntilUtc = nowUtc.Add(CircuitBreakerCooldown);
                }
            }
        }

        private static string GetUrlHost(string url)
        {
            if (string.IsNullOrEmpty(url)) return "";
            Uri parsed;
            return Uri.TryCreate(url, UriKind.Absolute, out parsed) ? parsed.Host : "";
        }

        public static string ExtractMangaDexUuid(string mangadexId, string sourceUrl)
        {
            if (!string.IsNullOrWhiteSpace(mangadexId))
            {
                string trimmedId = mangadexId.Trim();
                if (RawUuidRegex.IsMatch(trimmedId))
                {
                    return trimmedId.ToLowerInvariant();
                }
                Match idUrlMatch = MangaDexUrlUuidRegex.Match(trimmedId);
                if (idUrlMatch.Success)
                {
                    return idUrlMatch.Groups[1].Value.ToLowerInvariant();
                }
            }
            if (!string.IsNullOrWhiteSpace(sourceUrl))
            {
                Match urlMatch = MangaDexUrlUuidRegex.Match(sourceUrl.Trim());
                if (urlMatch.Success)
                {
                    return urlMatch.Groups[1].Value.ToLowerInvariant();
                }
            }
            return null;
        }

        public static bool TryParseMangaUpdatesLinkId(string raw, out long id)
        {
            id = 0;
            if (string.IsNullOrWhiteSpace(raw)) return false;
            string s = raw.Trim();
            bool allDigits = true;
            for (int i = 0; i < s.Length; i++)
            {
                char ch = s[i];
                if (ch < '0' || ch > '9')
                {
                    allDigits = false;
                    break;
                }
            }
            if (allDigits)
            {
                long decVal;
                if (long.TryParse(s, NumberStyles.None, CultureInfo.InvariantCulture, out decVal) && decVal > 0)
                {
                    id = decVal;
                    return true;
                }
                return false;
            }

            long acc = 0;
            for (int i = 0; i < s.Length; i++)
            {
                char ch = s[i];
                int digit;
                if (ch >= '0' && ch <= '9') digit = ch - '0';
                else if (ch >= 'a' && ch <= 'z') digit = 10 + (ch - 'a');
                else if (ch >= 'A' && ch <= 'Z') digit = 10 + (ch - 'A');
                else return false;

                if (acc > (long.MaxValue - digit) / 36L) return false;
                acc = acc * 36L + digit;
            }
            if (acc <= 0) return false;
            id = acc;
            return true;
        }

        private class CachedScoreEntry
        {
            public long UpdatedAtMs;
            public bool HasReviewFetched;
            public bool Partial;
            public Dictionary<string, object> Data;
        }

        private class SiteFetchResult
        {
            public bool Ok;
            public bool TransientError;
            public bool CircuitOpen;
            public bool HasMatched;
            public string Error;
            public Dictionary<string, object> SiteData;
            public Dictionary<string, object> ReviewData;
            public int DiscoveredMalId;
            public int DiscoveredAniListId;
            public long DiscoveredMangaUpdatesId;
            public string DiscoveredMangaDexUuid;
            public string DiscoveredPrimaryTitle;
            public List<string> DiscoveredAltTitles;
            public List<string> DiscoveredTitles;
            public double NormalizedScore;
            public bool HasScore;
        }

        private readonly object cacheLock = new object();
        private readonly string cachePath;
        private readonly ReviewScoreHttpTransport transport;
        private readonly bool skipRateLimit;
        private readonly ReviewScoreClock clock;
        private SupabaseLiveService supabaseService;
        private bool cacheLoaded;
        private readonly Dictionary<string, CachedScoreEntry> cache =
            new Dictionary<string, CachedScoreEntry>(StringComparer.Ordinal);

        public void SetSupabaseService(SupabaseLiveService service)
        {
            this.supabaseService = service;
        }

        public ReviewScoreService()
            : this(BridgeHelper.GetReviewScoresCachePath(), null, false, null)
        {
        }

        public ReviewScoreService(
            string cachePath,
            ReviewScoreHttpTransport transport,
            bool skipRateLimit,
            ReviewScoreClock clock)
        {
            this.cachePath = string.IsNullOrEmpty(cachePath) ? BridgeHelper.GetReviewScoresCachePath() : cachePath;
            this.transport = transport;
            this.skipRateLimit = skipRateLimit;
            this.clock = clock;
        }

        private static JavaScriptSerializer CreateSerializer()
        {
            JavaScriptSerializer ser = new JavaScriptSerializer();
            ser.MaxJsonLength = 8 * 1024 * 1024;
            return ser;
        }

        private DateTime NowUtc()
        {
            return clock != null ? clock() : DateTime.UtcNow;
        }

        private long NowUnixMs()
        {
            return (long)Math.Round((NowUtc() - UnixEpochUtc).TotalMilliseconds);
        }

        public static double? ComputeAverageScore(IEnumerable<double> normalizedScores)
        {
            if (normalizedScores == null) return null;
            double sum = 0.0;
            int count = 0;
            foreach (double s in normalizedScores)
            {
                if (s > 0.0 && !double.IsNaN(s) && !double.IsInfinity(s))
                {
                    sum += s;
                    count++;
                }
            }
            if (count == 0) return null;
            return Math.Round(sum / (double)count, 2, MidpointRounding.AwayFromZero);
        }

        public static string SanitizeReviewText(string raw, int maxChars)
        {
            if (string.IsNullOrWhiteSpace(raw) || maxChars <= 0) return "";
            string text = raw.Replace("\r\n", "\n").Replace("\r", "\n");
            // Strip AniList spoiler blocks first so hidden content never leaks.
            text = AniListSpoilerRegex.Replace(text, " ");
            text = text.Replace("~!", " ").Replace("!~", " ");
            text = HtmlLineBreakRegex.Replace(text, " ");
            text = HtmlTagRegex.Replace(text, " ");
            text = WebUtility.HtmlDecode(text);
            text = text.Replace('\u00A0', ' ');
            text = AniListMediaEmbedRegex.Replace(text, " ");
            text = MarkdownLinkRegex.Replace(text, "$1");
            text = BbCodeTagRegex.Replace(text, " ");
            text = MarkdownNoiseRegex.Replace(text, "");
            text = WhitespaceCollapseRegex.Replace(text, " ").Trim();

            if (text.Length <= maxChars) return text;
            if (maxChars <= 3) return text.Substring(0, maxChars);
            int cut = maxChars - 3;
            int lastSpace = text.LastIndexOf(' ', cut);
            if (lastSpace > maxChars / 2) cut = lastSpace;
            return text.Substring(0, cut).TrimEnd() + "...";
        }

        private static List<string> BuildQueryTitles(string title, IEnumerable<string> alternativeTitles)
        {
            List<string> list = new List<string>();
            HashSet<string> seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            if (!string.IsNullOrWhiteSpace(title))
            {
                string t = title.Trim();
                if (seen.Add(t)) list.Add(t);
            }
            if (alternativeTitles != null)
            {
                foreach (string alt in alternativeTitles)
                {
                    if (string.IsNullOrWhiteSpace(alt)) continue;
                    string a = alt.Trim();
                    if (seen.Add(a)) list.Add(a);
                }
            }
            return list;
        }

        private static List<string> MergeQueryTitles(List<string> baseTitles, List<string> extraA, List<string> extraB)
        {
            List<string> merged = new List<string>();
            HashSet<string> seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            AppendUniqueTitles(merged, seen, baseTitles);
            AppendUniqueTitles(merged, seen, extraA);
            AppendUniqueTitles(merged, seen, extraB);
            return merged;
        }

        private static void AppendUniqueTitles(List<string> target, HashSet<string> seen, List<string> source)
        {
            if (source == null) return;
            for (int i = 0; i < source.Count; i++)
            {
                string s = source[i];
                if (string.IsNullOrWhiteSpace(s)) continue;
                string trimmed = s.Trim();
                if (seen.Add(trimmed)) target.Add(trimmed);
            }
        }

        private static readonly Regex HonorificSuffixRegex =
            new Regex(@"(?:\s+(?:san|chan|kun|sama|sensei|senpai)|(?<=[a-z0-9]{2})(?:san|chan|kun|sama|sensei|senpai))\b", RegexOptions.Compiled);
        private static readonly Regex RomajiWoParticleRegex =
            new Regex(@"\bwo\b", RegexOptions.Compiled);

        private static string ExtractFirstSubtitlePrefix(string raw)
        {
            if (string.IsNullOrWhiteSpace(raw)) return "";
            string s = raw.Trim();
            int bestIdx = -1;

            for (int i = 1; i < s.Length; i++)
            {
                char ch = s[i];
                if (ch == ':')
                {
                    bool prevAlnum = char.IsLetterOrDigit(s[i - 1]);
                    bool nextAlnum = (i + 1 < s.Length) && char.IsLetterOrDigit(s[i + 1]);
                    if (prevAlnum && nextAlnum) continue;
                    bestIdx = i;
                    break;
                }
                if (ch == '~')
                {
                    bestIdx = i;
                    break;
                }
                if (i + 2 < s.Length && s[i] == ' ' && s[i + 2] == ' ' &&
                    (s[i + 1] == '-' || s[i + 1] == '\u2014' || s[i + 1] == '\u2013'))
                {
                    bestIdx = i;
                    break;
                }
                if (i + 1 < s.Length && s[i] == ' ' && s[i + 1] == '(')
                {
                    bestIdx = i;
                    break;
                }
            }

            if (bestIdx <= 0) return "";
            return s.Substring(0, bestIdx).Trim();
        }

        private static void MeasureNormalizedTitle(string normalized, out int wordCount, out int alnumCount)
        {
            wordCount = 0;
            alnumCount = 0;
            if (string.IsNullOrEmpty(normalized)) return;
            string[] words = normalized.Split(new char[] { ' ' }, StringSplitOptions.RemoveEmptyEntries);
            wordCount = words.Length;
            for (int i = 0; i < words.Length; i++)
            {
                alnumCount += words[i].Length;
            }
        }

        private static bool HasSafeSubtitlePrefixLength(string prefix)
        {
            string norm = SynopsisService.NormalizeTitleForMatch(prefix);
            int words;
            int alnum;
            MeasureNormalizedTitle(norm, out words, out alnum);
            return words >= 3 && alnum >= 18;
        }

        private static bool HasSafeVariantLength(string raw)
        {
            string norm = SynopsisService.NormalizeTitleForMatch(raw);
            int words;
            int alnum;
            MeasureNormalizedTitle(norm, out words, out alnum);
            return words >= 3 && alnum >= 14;
        }

        private static string NormalizeScoreVariant(string raw)
        {
            string s = SynopsisService.NormalizeTitleForMatch(raw);
            if (s.Length == 0) return "";
            s = HonorificSuffixRegex.Replace(s, "");
            s = RomajiWoParticleRegex.Replace(s, "o");
            s = WhitespaceCollapseRegex.Replace(s, " ").Trim();
            return s;
        }

        public static bool IsScoreTitleMatch(string query, string candidate)
        {
            if (string.IsNullOrWhiteSpace(query) || string.IsNullOrWhiteSpace(candidate))
            {
                return false;
            }

            double score;
            if (SynopsisService.IsStrictTitleMatch(query, candidate, out score))
            {
                return true;
            }

            string queryPrefix = ExtractFirstSubtitlePrefix(query);
            bool queryPrefixSafe = queryPrefix.Length > 0 && HasSafeSubtitlePrefixLength(queryPrefix);
            if (queryPrefixSafe && SynopsisService.IsStrictTitleMatch(queryPrefix, candidate, out score))
            {
                return true;
            }

            string candidatePrefix = ExtractFirstSubtitlePrefix(candidate);
            bool candidatePrefixSafe = candidatePrefix.Length > 0 && HasSafeSubtitlePrefixLength(candidatePrefix);
            if (candidatePrefixSafe && SynopsisService.IsStrictTitleMatch(candidatePrefix, query, out score))
            {
                return true;
            }

            if (HasSafeVariantLength(query) && HasSafeVariantLength(candidate))
            {
                string varQuery = NormalizeScoreVariant(query);
                string varCandidate = NormalizeScoreVariant(candidate);
                if (varQuery.Length > 0 && string.Equals(varQuery, varCandidate, StringComparison.Ordinal))
                {
                    return true;
                }
                if (queryPrefixSafe && string.Equals(NormalizeScoreVariant(queryPrefix), varCandidate, StringComparison.Ordinal))
                {
                    return true;
                }
                if (candidatePrefixSafe && string.Equals(NormalizeScoreVariant(candidatePrefix), varQuery, StringComparison.Ordinal))
                {
                    return true;
                }
            }

            return false;
        }

        private static bool MatchesAnyTitle(List<string> queryTitles, List<string> candidateTitles)
        {
            if (queryTitles == null || candidateTitles == null) return false;
            for (int q = 0; q < queryTitles.Count; q++)
            {
                for (int c = 0; c < candidateTitles.Count; c++)
                {
                    if (IsScoreTitleMatch(queryTitles[q], candidateTitles[c]))
                    {
                        return true;
                    }
                }
            }
            return false;
        }

        private static string BuildCacheKey(string cleanTitle, int anilistId, int malId, long mangaUpdatesId, string mangadexUuid)
        {
            string normTitle = SynopsisService.NormalizeTitleForMatch(cleanTitle);
            return "al:" + anilistId.ToString(CultureInfo.InvariantCulture) +
                "|mal:" + malId.ToString(CultureInfo.InvariantCulture) +
                "|mu:" + mangaUpdatesId.ToString(CultureInfo.InvariantCulture) +
                "|md:" + (mangadexUuid ?? "") +
                "|t:" + normTitle;
        }

        public Dictionary<string, object> Lookup(
            string title,
            IEnumerable<string> alternativeTitles,
            int malId,
            int anilistId,
            long mangaUpdatesId,
            bool includeReview)
        {
            return Lookup(title, alternativeTitles, malId, anilistId, mangaUpdatesId, includeReview, null, null, false);
        }

        public Dictionary<string, object> Lookup(
            string title,
            IEnumerable<string> alternativeTitles,
            int malId,
            int anilistId,
            long mangaUpdatesId,
            bool includeReview,
            string mangadexId,
            string sourceUrl,
            bool forceRefresh)
        {
            return Lookup(title, alternativeTitles, malId, anilistId, mangaUpdatesId, includeReview, mangadexId, sourceUrl, forceRefresh, false);
        }

        public Dictionary<string, object> Lookup(
            string title,
            IEnumerable<string> alternativeTitles,
            int malId,
            int anilistId,
            long mangaUpdatesId,
            bool includeReview,
            string mangadexId,
            string sourceUrl,
            bool forceRefresh,
            bool allowSharedCache)
        {
            string cleanTitle = (title ?? "").Trim();
            int safeMalId = malId > 0 ? malId : 0;
            int safeAnilistId = anilistId > 0 ? anilistId : 0;
            long safeMuId = mangaUpdatesId > 0 ? mangaUpdatesId : 0;
            string safeMdUuid = ExtractMangaDexUuid(mangadexId, sourceUrl) ?? "";

            if (safeAnilistId <= 0 && safeMalId <= 0 && safeMuId <= 0 && safeMdUuid.Length == 0 && cleanTitle.Length == 0)
            {
                Dictionary<string, object> bad = new Dictionary<string, object>();
                bad["ok"] = false;
                bad["code"] = "INVALID_REQUEST";
                bad["error"] = "Expected 'title' or at least one tracker ID.";
                return bad;
            }

            List<string> queryTitles = BuildQueryTitles(cleanTitle, alternativeTitles);
            string cacheKey = BuildCacheKey(cleanTitle, safeAnilistId, safeMalId, safeMuId, safeMdUuid);
            long nowMs = NowUnixMs();

            lock (cacheLock)
            {
                EnsureCacheLoadedLocked();
                CachedScoreEntry cached;
                if (!forceRefresh && cache.TryGetValue(cacheKey, out cached))
                {
                    int cachedVersion = cached.Data != null ? GetDictInt(cached.Data, "version", 0) : 0;
                    long ttlMs = cached.Partial
                        ? (long)PartialCacheTtl.TotalMilliseconds
                        : (long)CacheTtl.TotalMilliseconds;
                    bool fresh = cachedVersion >= SchemaVersion &&
                        (nowMs - cached.UpdatedAtMs) >= 0 &&
                        (nowMs - cached.UpdatedAtMs) < ttlMs;
                    if (fresh && (!includeReview || cached.HasReviewFetched) && cached.Data != null)
                    {
                        Dictionary<string, object> hitPayload = new Dictionary<string, object>();
                        hitPayload["ok"] = true;
                        hitPayload["data"] = CloneData(cached.Data, includeReview);
                        return hitPayload;
                    }
                    if (!fresh)
                    {
                        cache.Remove(cacheKey);
                    }
                }
            }

            // Check shared Supabase review-score cache before hitting external APIs (only when caller confirms non-private).
            if (allowSharedCache && !forceRefresh && !string.IsNullOrEmpty(cleanTitle) && supabaseService != null && supabaseService.IsConfigured)
            {
                Dictionary<string, object> sbHit = supabaseService.FetchCachedScoreSingle(cleanTitle);
                if (sbHit != null)
                {
                    bool sbReviewFetched = GetDictBool(sbHit, "reviewFetched");
                    if (!includeReview || sbReviewFetched)
                    {
                        long sbUpdatedAt = GetDictLong(sbHit, "updatedAt", nowMs);
                        bool sbPartial = GetDictBool(sbHit, "partial");
                        lock (cacheLock)
                        {
                            StoreCacheEntryLocked(cacheKey, sbUpdatedAt, sbReviewFetched, sbPartial, sbHit);
                        }
                        Dictionary<string, object> sbPayload = new Dictionary<string, object>();
                        sbPayload["ok"] = true;
                        sbPayload["data"] = CloneData(sbHit, includeReview);
                        return sbPayload;
                    }
                }
            }

            // Phase A (parallel): MangaDex metadata + AniList lookup concurrently.
            Task<SiteFetchResult> mdMetaTask = Task.Run(() => FetchMangaDexMetadata(cleanTitle, queryTitles, safeMdUuid));
            Task<SiteFetchResult> aniTask = Task.Run(() => FetchAniList(cleanTitle, queryTitles, safeAnilistId, safeMalId, includeReview));
            Task.WaitAll(mdMetaTask, aniTask);

            SiteFetchResult mdMetaRes = mdMetaTask.Result;
            SiteFetchResult aniRes = aniTask.Result;

            // Merge discovered IDs and expanded query titles (original + MangaDex + AniList).
            string matchedMdUuid = mdMetaRes.DiscoveredMangaDexUuid ?? "";
            int effectiveAniListId = safeAnilistId > 0 ? safeAnilistId : mdMetaRes.DiscoveredAniListId;
            int effectiveMalId = safeMalId > 0
                ? safeMalId
                : (aniRes.DiscoveredMalId > 0 ? aniRes.DiscoveredMalId : mdMetaRes.DiscoveredMalId);
            long effectiveMuId = safeMuId > 0 ? safeMuId : mdMetaRes.DiscoveredMangaUpdatesId;
            List<string> expandedTitles = MergeQueryTitles(queryTitles, mdMetaRes.DiscoveredTitles, aniRes.DiscoveredTitles);

            bool shouldRetryAniList = !aniRes.HasMatched &&
                !aniRes.CircuitOpen &&
                mdMetaRes.DiscoveredAniListId > 0 &&
                mdMetaRes.DiscoveredAniListId != safeAnilistId;

            // Phase B (parallel): MangaDex stats + MangaUpdates + Jikan + optional AniList-by-ID retry.
            List<Task> phaseBTasks = new List<Task>(4);
            Task<SiteFetchResult> mdStatsTask = null;
            if (matchedMdUuid.Length > 0)
            {
                mdStatsTask = Task.Run(() => FetchMangaDexStats(matchedMdUuid));
                phaseBTasks.Add(mdStatsTask);
            }
            Task<SiteFetchResult> muTask = Task.Run(() => FetchMangaUpdates(cleanTitle, expandedTitles, effectiveMuId));
            phaseBTasks.Add(muTask);
            Task<SiteFetchResult> malTask = Task.Run(() => FetchJikan(cleanTitle, expandedTitles, effectiveMalId));
            phaseBTasks.Add(malTask);
            Task<SiteFetchResult> aniRetryTask = null;
            if (shouldRetryAniList)
            {
                int retryId = mdMetaRes.DiscoveredAniListId;
                aniRetryTask = Task.Run(() => FetchAniList(cleanTitle, expandedTitles, retryId, 0, includeReview));
                phaseBTasks.Add(aniRetryTask);
            }
            Task.WaitAll(phaseBTasks.ToArray());

            SiteFetchResult mdStatsRes = mdStatsTask != null ? mdStatsTask.Result : null;
            SiteFetchResult muRes = muTask.Result;
            SiteFetchResult malRes = malTask.Result;
            SiteFetchResult aniRetryRes = aniRetryTask != null ? aniRetryTask.Result : null;

            if (aniRetryRes != null && aniRetryRes.Ok)
            {
                aniRes = aniRetryRes;
            }

            int cleanSuccesses = 0;
            bool hadTransientError = false;
            string lastError = "";

            // Phase C cross-bridge: only when Phase A missed MangaDex AND Phase B's MangaUpdates matched.
            bool muDiscoveredTitle = muRes.HasMatched &&
                (!string.IsNullOrEmpty(muRes.DiscoveredPrimaryTitle) ||
                 (muRes.DiscoveredAltTitles != null && muRes.DiscoveredAltTitles.Count > 0));
            if (matchedMdUuid.Length == 0 && !mdMetaRes.CircuitOpen && !mdMetaRes.TransientError && muDiscoveredTitle)
            {
                List<string> muPrimaryList = !string.IsNullOrEmpty(muRes.DiscoveredPrimaryTitle)
                    ? new List<string>(new string[] { muRes.DiscoveredPrimaryTitle })
                    : null;
                List<string> phaseCTitles = MergeQueryTitles(expandedTitles, muPrimaryList, muRes.DiscoveredAltTitles);

                List<string> phaseCQueries = new List<string>(2);
                HashSet<string> seenQueries = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                if (!string.IsNullOrEmpty(cleanTitle)) seenQueries.Add(cleanTitle);
                if (!string.IsNullOrEmpty(muRes.DiscoveredPrimaryTitle) && seenQueries.Add(muRes.DiscoveredPrimaryTitle))
                {
                    phaseCQueries.Add(muRes.DiscoveredPrimaryTitle);
                }
                if (muRes.DiscoveredAltTitles != null && phaseCQueries.Count < 2)
                {
                    for (int i = 0; i < muRes.DiscoveredAltTitles.Count && phaseCQueries.Count < 2; i++)
                    {
                        string alt = (muRes.DiscoveredAltTitles[i] ?? "").Trim();
                        if (alt.Length > 0 && seenQueries.Add(alt))
                        {
                            phaseCQueries.Add(alt);
                        }
                    }
                }

                SiteFetchResult phaseCMdMeta = null;
                for (int i = 0; i < phaseCQueries.Count; i++)
                {
                    SiteFetchResult cMeta = FetchMangaDexMetadata(phaseCQueries[i], phaseCTitles, "");
                    if (cMeta.TransientError || cMeta.CircuitOpen)
                    {
                        hadTransientError = true;
                        if (!string.IsNullOrEmpty(cMeta.Error)) lastError = cMeta.Error;
                    }
                    if (!string.IsNullOrEmpty(cMeta.DiscoveredMangaDexUuid))
                    {
                        phaseCMdMeta = cMeta;
                        break;
                    }
                    if (cMeta.CircuitOpen) break;
                }

                if (phaseCMdMeta != null && !string.IsNullOrEmpty(phaseCMdMeta.DiscoveredMangaDexUuid))
                {
                    matchedMdUuid = phaseCMdMeta.DiscoveredMangaDexUuid;
                    phaseCTitles = MergeQueryTitles(phaseCTitles, phaseCMdMeta.DiscoveredTitles, null);

                    List<Task> phaseCTasks = new List<Task>(3);
                    Task<SiteFetchResult> mdStatsCTask = Task.Run(() => FetchMangaDexStats(matchedMdUuid));
                    phaseCTasks.Add(mdStatsCTask);

                    Task<SiteFetchResult> aniCTask = null;
                    if (!aniRes.HasScore && !aniRes.CircuitOpen && phaseCMdMeta.DiscoveredAniListId > 0)
                    {
                        int cAniId = phaseCMdMeta.DiscoveredAniListId;
                        aniCTask = Task.Run(() => FetchAniList(cleanTitle, phaseCTitles, cAniId, 0, includeReview));
                        phaseCTasks.Add(aniCTask);
                    }

                    Task<SiteFetchResult> malCTask = null;
                    if (!malRes.HasScore && !malRes.CircuitOpen && phaseCMdMeta.DiscoveredMalId > 0)
                    {
                        int cMalId = phaseCMdMeta.DiscoveredMalId;
                        malCTask = Task.Run(() => FetchJikan(cleanTitle, phaseCTitles, cMalId));
                        phaseCTasks.Add(malCTask);
                    }

                    Task.WaitAll(phaseCTasks.ToArray());
                    mdStatsRes = mdStatsCTask.Result;

                    if (aniCTask != null)
                    {
                        SiteFetchResult aniCRes = aniCTask.Result;
                        if (aniCRes.Ok && (aniCRes.HasScore || aniCRes.ReviewData != null || !aniRes.Ok))
                        {
                            aniRes = aniCRes;
                        }
                        else
                        {
                            if (aniCRes.TransientError || aniCRes.CircuitOpen) hadTransientError = true;
                            if (!string.IsNullOrEmpty(aniCRes.Error)) lastError = aniCRes.Error;
                        }
                    }

                    if (malCTask != null)
                    {
                        SiteFetchResult malCRes = malCTask.Result;
                        if (malCRes.Ok && (malCRes.HasScore || !malRes.Ok))
                        {
                            malRes = malCRes;
                        }
                        else
                        {
                            if (malCRes.TransientError || malCRes.CircuitOpen) hadTransientError = true;
                            if (!string.IsNullOrEmpty(malCRes.Error)) lastError = malCRes.Error;
                        }
                    }
                }
            }

            Dictionary<string, object> sites = new Dictionary<string, object>();
            List<double> normalizedScores = new List<double>();
            Dictionary<string, object> reviewObj = null;

            // Collect MangaDex metadata + stats
            if (mdMetaRes.Ok) cleanSuccesses++;
            else if (!string.IsNullOrEmpty(mdMetaRes.Error)) lastError = mdMetaRes.Error;
            if (mdMetaRes.TransientError || mdMetaRes.CircuitOpen) hadTransientError = true;

            if (mdStatsRes != null)
            {
                if (mdStatsRes.Ok) cleanSuccesses++;
                else if (!string.IsNullOrEmpty(mdStatsRes.Error)) lastError = mdStatsRes.Error;
                if (mdStatsRes.TransientError || mdStatsRes.CircuitOpen) hadTransientError = true;
                if (mdStatsRes.HasScore && mdStatsRes.SiteData != null)
                {
                    sites["mangadex"] = mdStatsRes.SiteData;
                    normalizedScores.Add(mdStatsRes.NormalizedScore);
                }
            }

            // Collect AniList
            if (aniRes.Ok) cleanSuccesses++;
            else if (!string.IsNullOrEmpty(aniRes.Error)) lastError = aniRes.Error;
            if (aniRes.TransientError || aniRes.CircuitOpen) hadTransientError = true;
            if (aniRes.HasScore && aniRes.SiteData != null)
            {
                sites["anilist"] = aniRes.SiteData;
                normalizedScores.Add(aniRes.NormalizedScore);
            }
            if (includeReview && aniRes.ReviewData != null)
            {
                reviewObj = aniRes.ReviewData;
            }

            // Collect MyAnimeList via Jikan v4
            if (malRes.Ok) cleanSuccesses++;
            else if (!string.IsNullOrEmpty(malRes.Error)) lastError = malRes.Error;
            if (malRes.TransientError || malRes.CircuitOpen) hadTransientError = true;
            if (malRes.HasScore && malRes.SiteData != null)
            {
                sites["mal"] = malRes.SiteData;
                normalizedScores.Add(malRes.NormalizedScore);
            }

            // Collect MangaUpdates v1
            if (muRes.Ok) cleanSuccesses++;
            else if (!string.IsNullOrEmpty(muRes.Error)) lastError = muRes.Error;
            if (muRes.TransientError || muRes.CircuitOpen) hadTransientError = true;
            if (muRes.HasScore && muRes.SiteData != null)
            {
                sites["mangaupdates"] = muRes.SiteData;
                normalizedScores.Add(muRes.NormalizedScore);
            }

            if (cleanSuccesses == 0 && sites.Count == 0 && !string.IsNullOrEmpty(lastError))
            {
                Dictionary<string, object> fail = new Dictionary<string, object>();
                fail["ok"] = false;
                fail["code"] = "UPSTREAM_ERROR";
                fail["error"] = lastError;
                return fail;
            }

            double? avgScore = ComputeAverageScore(normalizedScores);
            long updatedAtMs = NowUnixMs();

            Dictionary<string, object> data = new Dictionary<string, object>();
            data["version"] = SchemaVersion;
            data["updatedAt"] = updatedAtMs;
            data["reviewFetched"] = includeReview;
            data["partial"] = hadTransientError;
            data["averageScore"] = avgScore.HasValue ? (object)avgScore.Value : null;
            data["sites"] = sites;
            data["review"] = includeReview ? (object)reviewObj : null;

            // Always cache whenever at least one host succeeded cleanly (even partial or unrated).
            if (cleanSuccesses > 0)
            {
                lock (cacheLock)
                {
                    StoreCacheEntryLocked(cacheKey, updatedAtMs, includeReview, hadTransientError, data);
                }
                if (allowSharedCache && !string.IsNullOrEmpty(cleanTitle) && supabaseService != null && supabaseService.IsConfigured)
                {
                    supabaseService.PushScoresAsync(cleanTitle, CloneData(data, true));
                }
            }

            Dictionary<string, object> okPayload = new Dictionary<string, object>();
            okPayload["ok"] = true;
            okPayload["data"] = CloneData(data, includeReview);
            return okPayload;
        }

        private SiteFetchResult FetchMangaDexMetadata(string cleanTitle, List<string> queryTitles, string mangadexUuid)
        {
            SiteFetchResult res = new SiteFetchResult();
            bool hasUuid = !string.IsNullOrEmpty(mangadexUuid);
            if (!hasUuid && cleanTitle.Length == 0)
            {
                res.Ok = true;
                return res;
            }

            try
            {
                string url = hasUuid
                    ? (MangaDexApiBase + "/manga/" + Uri.EscapeDataString(mangadexUuid))
                    : (MangaDexApiBase + "/manga?title=" + Uri.EscapeDataString(cleanTitle) +
                        "&limit=5&contentRating[]=safe&contentRating[]=suggestive&contentRating[]=erotica&contentRating[]=pornographic");

                bool transientErr;
                bool circuitOpen;
                string httpErr;
                Dictionary<string, object> root = HttpGetJson(url, out transientErr, out circuitOpen, out httpErr);
                if (root == null)
                {
                    res.TransientError = transientErr;
                    res.CircuitOpen = circuitOpen;
                    res.Error = httpErr;
                    if (string.IsNullOrEmpty(httpErr)) res.Ok = true;
                    return res;
                }

                Dictionary<string, object> matched = null;
                if (hasUuid)
                {
                    matched = GetDict(root, "data");
                }
                else if (root.ContainsKey("data") && root["data"] is System.Collections.IEnumerable)
                {
                    foreach (object itemObj in (System.Collections.IEnumerable)root["data"])
                    {
                        Dictionary<string, object> item = itemObj as Dictionary<string, object>;
                        if (item == null) continue;
                        List<string> candidates = ExtractMangaDexCandidateTitles(item, false);
                        if (MatchesAnyTitle(queryTitles, candidates))
                        {
                            matched = item;
                            break;
                        }
                    }
                }

                res.Ok = true;
                if (matched == null) return res;

                string rawId = GetDictString(matched, "id").Trim();
                string normalizedUuid = ExtractMangaDexUuid(rawId, null) ?? (hasUuid ? mangadexUuid : null);
                if (string.IsNullOrEmpty(normalizedUuid)) return res;

                res.HasMatched = true;
                res.DiscoveredMangaDexUuid = normalizedUuid;
                res.DiscoveredTitles = ExtractMangaDexCandidateTitles(matched, true);

                Dictionary<string, object> attrs = GetDict(matched, "attributes");
                Dictionary<string, object> links = attrs != null ? GetDict(attrs, "links") : null;
                if (links != null)
                {
                    int alId;
                    if (int.TryParse(GetDictString(links, "al").Trim(), NumberStyles.Integer, CultureInfo.InvariantCulture, out alId) && alId > 0)
                    {
                        res.DiscoveredAniListId = alId;
                    }
                    int malId;
                    if (int.TryParse(GetDictString(links, "mal").Trim(), NumberStyles.Integer, CultureInfo.InvariantCulture, out malId) && malId > 0)
                    {
                        res.DiscoveredMalId = malId;
                    }
                    long muId;
                    if (TryParseMangaUpdatesLinkId(GetDictString(links, "mu"), out muId) && muId > 0)
                    {
                        res.DiscoveredMangaUpdatesId = muId;
                    }
                }
            }
            catch (Exception ex)
            {
                res.TransientError = true;
                res.Error = "MangaDex metadata lookup failed: " + ex.Message;
            }
            return res;
        }

        private SiteFetchResult FetchMangaDexStats(string uuid)
        {
            SiteFetchResult res = new SiteFetchResult();
            if (string.IsNullOrEmpty(uuid))
            {
                res.Ok = true;
                return res;
            }

            try
            {
                string url = MangaDexApiBase + "/statistics/manga/" + Uri.EscapeDataString(uuid);
                bool transientErr;
                bool circuitOpen;
                string httpErr;
                Dictionary<string, object> root = HttpGetJson(url, out transientErr, out circuitOpen, out httpErr);
                if (root == null)
                {
                    res.TransientError = transientErr;
                    res.CircuitOpen = circuitOpen;
                    res.Error = httpErr;
                    if (string.IsNullOrEmpty(httpErr)) res.Ok = true;
                    return res;
                }

                res.Ok = true;
                Dictionary<string, object> statsMap = GetDict(root, "statistics");
                if (statsMap == null) return res;

                Dictionary<string, object> entry = GetDict(statsMap, uuid);
                if (entry == null)
                {
                    foreach (KeyValuePair<string, object> kv in statsMap)
                    {
                        if (string.Equals(kv.Key, uuid, StringComparison.OrdinalIgnoreCase))
                        {
                            entry = kv.Value as Dictionary<string, object>;
                            break;
                        }
                    }
                }
                if (entry == null) return res;

                Dictionary<string, object> rating = GetDict(entry, "rating");
                if (rating == null) return res;

                double rawScore = GetDictDouble(rating, "bayesian", 0.0);
                if (rawScore <= 0.0) rawScore = GetDictDouble(rating, "average", 0.0);
                if (rawScore <= 0.0) return res;

                long votes = GetDictLong(entry, "follows", 0);
                double normalized = Math.Round(rawScore, 2, MidpointRounding.AwayFromZero);
                Dictionary<string, object> site = new Dictionary<string, object>();
                site["score"] = normalized;
                site["rawScore"] = rawScore;
                site["scale"] = 10;
                site["votes"] = votes > 0 ? votes : 0;
                site["remoteId"] = uuid;
                site["url"] = "https://mangadex.org/title/" + uuid;
                res.SiteData = site;
                res.NormalizedScore = normalized;
                res.HasScore = true;
            }
            catch (Exception ex)
            {
                res.TransientError = true;
                res.Error = "MangaDex statistics lookup failed: " + ex.Message;
            }
            return res;
        }

        private SiteFetchResult FetchAniList(
            string cleanTitle,
            List<string> queryTitles,
            int anilistId,
            int malId,
            bool includeReview)
        {
            SiteFetchResult res = new SiteFetchResult();
            if (anilistId <= 0 && malId <= 0 && cleanTitle.Length == 0)
            {
                res.Ok = true;
                return res;
            }

            try
            {
                string fields = includeReview ? (AniListBaseFields + " " + AniListReviewField) : AniListBaseFields;
                Dictionary<string, object> vars = new Dictionary<string, object>();
                Dictionary<string, object> reqBody = new Dictionary<string, object>();

                bool isDirect = false;
                if (anilistId > 0)
                {
                    isDirect = true;
                    vars["id"] = anilistId;
                    reqBody["query"] = "query ($id: Int) { Media(id: $id, type: MANGA) { " + fields + " } }";
                }
                else if (malId > 0)
                {
                    isDirect = true;
                    vars["idMal"] = malId;
                    reqBody["query"] = "query ($idMal: Int) { Media(idMal: $idMal, type: MANGA) { " + fields + " } }";
                }
                else
                {
                    vars["search"] = cleanTitle;
                    reqBody["query"] = "query ($search: String) { Page(page: 1, perPage: 5) { media(search: $search, type: MANGA, sort: SEARCH_MATCH) { " + fields + " } } }";
                }
                reqBody["variables"] = vars;

                bool transientErr;
                bool circuitOpen;
                string httpErr;
                Dictionary<string, object> root = HttpPostJson(AniListEndpoint, reqBody, out transientErr, out circuitOpen, out httpErr);
                if (root == null)
                {
                    res.TransientError = transientErr;
                    res.CircuitOpen = circuitOpen;
                    res.Error = httpErr;
                    if (string.IsNullOrEmpty(httpErr)) res.Ok = true;
                    return res;
                }

                Dictionary<string, object> data = GetDict(root, "data");
                Dictionary<string, object> matched = null;
                if (isDirect)
                {
                    matched = GetDict(data, "Media");
                }
                else
                {
                    Dictionary<string, object> page = GetDict(data, "Page");
                    if (page != null && page.ContainsKey("media") && page["media"] is System.Collections.IEnumerable)
                    {
                        foreach (object itemObj in (System.Collections.IEnumerable)page["media"])
                        {
                            Dictionary<string, object> media = itemObj as Dictionary<string, object>;
                            if (media == null) continue;
                            List<string> candidates = ExtractAniListCandidateTitles(media);
                            if (MatchesAnyTitle(queryTitles, candidates))
                            {
                                matched = media;
                                break;
                            }
                        }
                    }
                }

                res.Ok = true;
                if (matched == null) return res;

                res.HasMatched = true;
                long id = GetDictLong(matched, "id", 0);
                int idMal = GetDictInt(matched, "idMal", 0);
                if (idMal > 0) res.DiscoveredMalId = idMal;
                Dictionary<string, object> aniTitleObj = GetDict(matched, "title");
                if (aniTitleObj != null)
                {
                    List<string> discTitles = new List<string>();
                    AddIfNonEmpty(discTitles, GetDictString(aniTitleObj, "english"));
                    AddIfNonEmpty(discTitles, GetDictString(aniTitleObj, "romaji"));
                    res.DiscoveredTitles = discTitles;
                }

                double rawScore = GetDictDouble(matched, "averageScore", 0.0);
                if (rawScore <= 0.0) rawScore = GetDictDouble(matched, "meanScore", 0.0);
                long votes = GetDictLong(matched, "popularity", 0);
                string siteUrl = GetDictString(matched, "siteUrl").Trim();
                if (siteUrl.Length == 0 && id > 0)
                {
                    siteUrl = "https://anilist.co/manga/" + id.ToString(CultureInfo.InvariantCulture);
                }

                if (rawScore > 0.0)
                {
                    double normalized = Math.Round(rawScore / 10.0, 2, MidpointRounding.AwayFromZero);
                    Dictionary<string, object> site = new Dictionary<string, object>();
                    site["score"] = normalized;
                    site["rawScore"] = rawScore;
                    site["scale"] = 100;
                    site["votes"] = votes > 0 ? votes : 0;
                    site["remoteId"] = id;
                    site["url"] = siteUrl;
                    res.SiteData = site;
                    res.NormalizedScore = normalized;
                    res.HasScore = true;
                }

                if (includeReview)
                {
                    Dictionary<string, object> reviewsConn = GetDict(matched, "reviews");
                    if (reviewsConn != null && reviewsConn.ContainsKey("nodes") && reviewsConn["nodes"] is System.Collections.IEnumerable)
                    {
                        foreach (object nodeObj in (System.Collections.IEnumerable)reviewsConn["nodes"])
                        {
                            Dictionary<string, object> node = nodeObj as Dictionary<string, object>;
                            if (node == null) continue;
                            string summaryRaw = GetDictString(node, "summary");
                            if (string.IsNullOrWhiteSpace(summaryRaw)) summaryRaw = GetDictString(node, "body");
                            string cleanSummary = SanitizeReviewText(summaryRaw, MaxReviewChars);
                            if (cleanSummary.Length == 0) continue;

                            long reviewId = GetDictLong(node, "id", 0);
                            int revScore = GetDictInt(node, "score", 0);
                            int revRating = revScore > 0 ? revScore : GetDictInt(node, "rating", 0);
                            Dictionary<string, object> user = GetDict(node, "user");
                            string author = user != null ? GetDictString(user, "name").Trim() : "";
                            string revUrl = GetDictString(node, "siteUrl").Trim();
                            if (revUrl.Length == 0 && reviewId > 0)
                            {
                                revUrl = "https://anilist.co/review/" + reviewId.ToString(CultureInfo.InvariantCulture);
                            }

                            Dictionary<string, object> rev = new Dictionary<string, object>();
                            rev["source"] = "AniList";
                            rev["summary"] = cleanSummary;
                            rev["rating"] = revRating > 0 ? (object)revRating : null;
                            rev["author"] = author;
                            rev["url"] = revUrl;
                            res.ReviewData = rev;
                            break;
                        }
                    }
                }
            }
            catch (Exception ex)
            {
                res.TransientError = true;
                res.Error = "AniList score lookup failed: " + ex.Message;
            }
            return res;
        }

        private SiteFetchResult FetchJikan(string cleanTitle, List<string> queryTitles, int malId)
        {
            SiteFetchResult res = new SiteFetchResult();
            if (malId <= 0 && cleanTitle.Length == 0)
            {
                res.Ok = true;
                return res;
            }

            try
            {
                bool isDirect = malId > 0;
                string url = isDirect
                    ? ("https://api.jikan.moe/v4/manga/" + malId.ToString(CultureInfo.InvariantCulture))
                    : ("https://api.jikan.moe/v4/manga?q=" + Uri.EscapeDataString(cleanTitle) + "&limit=5");

                bool transientErr;
                bool circuitOpen;
                string httpErr;
                Dictionary<string, object> root = HttpGetJson(url, out transientErr, out circuitOpen, out httpErr);
                if (root == null)
                {
                    res.TransientError = transientErr;
                    res.CircuitOpen = circuitOpen;
                    res.Error = httpErr;
                    if (string.IsNullOrEmpty(httpErr)) res.Ok = true;
                    return res;
                }

                Dictionary<string, object> matched = null;
                if (isDirect)
                {
                    matched = GetDict(root, "data");
                }
                else if (root.ContainsKey("data") && root["data"] is System.Collections.IEnumerable)
                {
                    foreach (object itemObj in (System.Collections.IEnumerable)root["data"])
                    {
                        Dictionary<string, object> item = itemObj as Dictionary<string, object>;
                        if (item == null) continue;
                        List<string> candidates = ExtractJikanCandidateTitles(item);
                        if (MatchesAnyTitle(queryTitles, candidates))
                        {
                            matched = item;
                            break;
                        }
                    }
                }

                res.Ok = true;
                if (matched == null) return res;

                res.HasMatched = true;
                double rawScore = GetDictDouble(matched, "score", 0.0);
                if (rawScore <= 0.0) return res;

                long remoteId = GetDictLong(matched, "mal_id", malId);
                long votes = GetDictLong(matched, "scored_by", 0);
                string siteUrl = GetDictString(matched, "url").Trim();
                if (siteUrl.Length == 0 && remoteId > 0)
                {
                    siteUrl = "https://myanimelist.net/manga/" + remoteId.ToString(CultureInfo.InvariantCulture);
                }

                double normalized = Math.Round(rawScore, 2, MidpointRounding.AwayFromZero);
                Dictionary<string, object> site = new Dictionary<string, object>();
                site["score"] = normalized;
                site["rawScore"] = rawScore;
                site["scale"] = 10;
                site["votes"] = votes > 0 ? votes : 0;
                site["remoteId"] = remoteId;
                site["url"] = siteUrl;
                res.SiteData = site;
                res.NormalizedScore = normalized;
                res.HasScore = true;
            }
            catch (Exception ex)
            {
                res.TransientError = true;
                res.Error = "MyAnimeList score lookup failed: " + ex.Message;
            }
            return res;
        }

        private SiteFetchResult FetchMangaUpdates(string cleanTitle, List<string> queryTitles, long mangaUpdatesId)
        {
            SiteFetchResult res = new SiteFetchResult();
            if (mangaUpdatesId <= 0 && cleanTitle.Length == 0)
            {
                res.Ok = true;
                return res;
            }

            try
            {
                bool transientErr;
                bool circuitOpen;
                string httpErr;
                Dictionary<string, object> matched = null;

                if (mangaUpdatesId > 0)
                {
                    string url = "https://api.mangaupdates.com/v1/series/" + mangaUpdatesId.ToString(CultureInfo.InvariantCulture);
                    matched = HttpGetJson(url, out transientErr, out circuitOpen, out httpErr);
                    if (matched == null)
                    {
                        res.TransientError = transientErr;
                        res.CircuitOpen = circuitOpen;
                        res.Error = httpErr;
                        if (string.IsNullOrEmpty(httpErr)) res.Ok = true;
                        return res;
                    }
                }
                else
                {
                    Dictionary<string, object> reqBody = new Dictionary<string, object>();
                    reqBody["search"] = cleanTitle;
                    reqBody["perpage"] = 5;
                    Dictionary<string, object> root = HttpPostJson(
                        "https://api.mangaupdates.com/v1/series/search",
                        reqBody,
                        out transientErr,
                        out circuitOpen,
                        out httpErr);
                    if (root == null)
                    {
                        res.TransientError = transientErr;
                        res.CircuitOpen = circuitOpen;
                        res.Error = httpErr;
                        if (string.IsNullOrEmpty(httpErr)) res.Ok = true;
                        return res;
                    }
                    if (root.ContainsKey("results") && root["results"] is System.Collections.IEnumerable)
                    {
                        List<long> topCandidateIds = new List<long>(2);
                        foreach (object itemObj in (System.Collections.IEnumerable)root["results"])
                        {
                            Dictionary<string, object> item = itemObj as Dictionary<string, object>;
                            if (item == null) continue;
                            Dictionary<string, object> rec = GetDict(item, "record");
                            if (rec == null) continue;
                            List<string> candidates = ExtractMangaUpdatesCandidateTitles(rec);
                            if (MatchesAnyTitle(queryTitles, candidates))
                            {
                                matched = rec;
                                break;
                            }
                            if (topCandidateIds.Count < 2)
                            {
                                long sid = GetDictLong(rec, "series_id", 0);
                                if (sid > 0 && !topCandidateIds.Contains(sid))
                                {
                                    topCandidateIds.Add(sid);
                                }
                            }
                        }

                        // Search results omit `associated` titles; inspect the top 2 series details when unmatched.
                        if (matched == null && topCandidateIds.Count > 0)
                        {
                            for (int i = 0; i < topCandidateIds.Count; i++)
                            {
                                bool detailTransient;
                                bool detailCircuitOpen;
                                string detailErr;
                                string detailUrl = "https://api.mangaupdates.com/v1/series/" +
                                    topCandidateIds[i].ToString(CultureInfo.InvariantCulture);
                                Dictionary<string, object> detail = HttpGetJson(
                                    detailUrl,
                                    out detailTransient,
                                    out detailCircuitOpen,
                                    out detailErr);
                                if (detail == null)
                                {
                                    if (detailTransient) res.TransientError = true;
                                    if (detailCircuitOpen)
                                    {
                                        res.CircuitOpen = true;
                                        if (!string.IsNullOrEmpty(detailErr)) res.Error = detailErr;
                                        break;
                                    }
                                    if (!string.IsNullOrEmpty(detailErr)) res.Error = detailErr;
                                    continue;
                                }
                                List<string> detailCandidates = ExtractMangaUpdatesCandidateTitles(detail);
                                if (MatchesAnyTitle(queryTitles, detailCandidates))
                                {
                                    matched = detail;
                                    break;
                                }
                            }
                        }
                    }
                }

                res.Ok = true;
                if (matched == null) return res;

                res.HasMatched = true;
                string primaryTitle = WebUtility.HtmlDecode(GetDictString(matched, "title")).Trim();
                if (primaryTitle.Length > 0)
                {
                    res.DiscoveredPrimaryTitle = primaryTitle;
                }
                res.DiscoveredAltTitles = ExtractMangaUpdatesCandidateTitles(matched);

                double rawScore = GetDictDouble(matched, "bayesian_rating", 0.0);
                if (rawScore <= 0.0) return res;

                long remoteId = GetDictLong(matched, "series_id", mangaUpdatesId);
                long votes = GetDictLong(matched, "rating_votes", 0);
                string siteUrl = GetDictString(matched, "url").Trim();
                if (siteUrl.Length == 0 && remoteId > 0)
                {
                    siteUrl = "https://www.mangaupdates.com/series.html?id=" + remoteId.ToString(CultureInfo.InvariantCulture);
                }

                double normalized = Math.Round(rawScore, 2, MidpointRounding.AwayFromZero);
                Dictionary<string, object> site = new Dictionary<string, object>();
                site["score"] = normalized;
                site["rawScore"] = rawScore;
                site["scale"] = 10;
                site["votes"] = votes > 0 ? votes : 0;
                site["remoteId"] = remoteId;
                site["url"] = siteUrl;
                res.SiteData = site;
                res.NormalizedScore = normalized;
                res.HasScore = true;
            }
            catch (Exception ex)
            {
                res.TransientError = true;
                res.Error = "MangaUpdates score lookup failed: " + ex.Message;
            }
            return res;
        }

        private static List<string> ExtractMangaDexCandidateTitles(Dictionary<string, object> manga, bool englishRomajiOnly)
        {
            List<string> titles = new List<string>();
            if (manga == null) return titles;
            Dictionary<string, object> attrs = GetDict(manga, "attributes");
            if (attrs == null) return titles;

            Dictionary<string, object> primaryTitle = GetDict(attrs, "title");
            if (primaryTitle != null)
            {
                foreach (KeyValuePair<string, object> kv in primaryTitle)
                {
                    if (kv.Value == null) continue;
                    if (englishRomajiOnly && !IsEnglishOrRomajiLang(kv.Key)) continue;
                    AddIfNonEmpty(titles, Convert.ToString(kv.Value));
                }
            }

            if (attrs.ContainsKey("altTitles") && attrs["altTitles"] is System.Collections.IEnumerable &&
                !(attrs["altTitles"] is string) && !(attrs["altTitles"] is Dictionary<string, object>))
            {
                foreach (object altObj in (System.Collections.IEnumerable)attrs["altTitles"])
                {
                    Dictionary<string, object> altDict = altObj as Dictionary<string, object>;
                    if (altDict == null) continue;
                    foreach (KeyValuePair<string, object> kv in altDict)
                    {
                        if (kv.Value == null) continue;
                        if (englishRomajiOnly && !IsEnglishOrRomajiLang(kv.Key)) continue;
                        AddIfNonEmpty(titles, Convert.ToString(kv.Value));
                    }
                }
            }
            return titles;
        }

        private static bool IsEnglishOrRomajiLang(string lang)
        {
            if (string.IsNullOrEmpty(lang)) return false;
            string l = lang.Trim().ToLowerInvariant();
            return l == "en" || l == "ja-ro" || l == "ko-ro" || l == "zh-ro" || l.StartsWith("en-");
        }

        private static List<string> ExtractAniListCandidateTitles(Dictionary<string, object> media)
        {
            List<string> titles = new List<string>();
            if (media == null) return titles;
            Dictionary<string, object> t = GetDict(media, "title");
            if (t != null)
            {
                AddIfNonEmpty(titles, GetDictString(t, "english"));
                AddIfNonEmpty(titles, GetDictString(t, "romaji"));
                AddIfNonEmpty(titles, GetDictString(t, "native"));
            }
            if (media.ContainsKey("synonyms") && media["synonyms"] is System.Collections.IEnumerable &&
                !(media["synonyms"] is string) && !(media["synonyms"] is Dictionary<string, object>))
            {
                foreach (object s in (System.Collections.IEnumerable)media["synonyms"])
                {
                    AddIfNonEmpty(titles, s != null ? Convert.ToString(s) : "");
                }
            }
            return titles;
        }

        private static List<string> ExtractJikanCandidateTitles(Dictionary<string, object> item)
        {
            List<string> titles = new List<string>();
            if (item == null) return titles;
            AddIfNonEmpty(titles, GetDictString(item, "title"));
            AddIfNonEmpty(titles, GetDictString(item, "title_english"));
            AddIfNonEmpty(titles, GetDictString(item, "title_japanese"));
            if (item.ContainsKey("titles") && item["titles"] is System.Collections.IEnumerable &&
                !(item["titles"] is string) && !(item["titles"] is Dictionary<string, object>))
            {
                foreach (object tObj in (System.Collections.IEnumerable)item["titles"])
                {
                    Dictionary<string, object> tDict = tObj as Dictionary<string, object>;
                    if (tDict != null) AddIfNonEmpty(titles, GetDictString(tDict, "title"));
                }
            }
            return titles;
        }

        private static List<string> ExtractMangaUpdatesCandidateTitles(Dictionary<string, object> record)
        {
            List<string> titles = new List<string>();
            if (record == null) return titles;
            AddIfNonEmpty(titles, WebUtility.HtmlDecode(GetDictString(record, "title")));
            if (record.ContainsKey("associated") && record["associated"] is System.Collections.IEnumerable &&
                !(record["associated"] is string) && !(record["associated"] is Dictionary<string, object>))
            {
                foreach (object aObj in (System.Collections.IEnumerable)record["associated"])
                {
                    Dictionary<string, object> aDict = aObj as Dictionary<string, object>;
                    if (aDict != null) AddIfNonEmpty(titles, WebUtility.HtmlDecode(GetDictString(aDict, "title")));
                }
            }
            return titles;
        }

        private void EnsureCacheLoadedLocked()
        {
            if (cacheLoaded) return;
            cacheLoaded = true;
            if (!File.Exists(cachePath)) return;
            try
            {
                string raw = File.ReadAllText(cachePath, Encoding.UTF8);
                if (string.IsNullOrWhiteSpace(raw)) return;
                Dictionary<string, object> root = CreateSerializer().Deserialize<Dictionary<string, object>>(raw);
                int rootVersion = GetDictInt(root, "version", 0);
                Dictionary<string, object> entries = GetDict(root, "entries");
                if (entries == null) return;
                long nowMs = NowUnixMs();
                foreach (KeyValuePair<string, object> kv in entries)
                {
                    Dictionary<string, object> eDict = kv.Value as Dictionary<string, object>;
                    if (eDict == null) continue;
                    Dictionary<string, object> data = GetDict(eDict, "data");
                    if (data == null) continue;
                    int entryVersion = data.ContainsKey("version")
                        ? GetDictInt(data, "version", 0)
                        : (eDict.ContainsKey("version") ? GetDictInt(eDict, "version", 0) : rootVersion);
                    if (entryVersion < SchemaVersion) continue;
                    bool isPartial = eDict.ContainsKey("partial")
                        ? GetDictBool(eDict, "partial")
                        : GetDictBool(data, "partial");
                    long ttlMs = isPartial
                        ? (long)PartialCacheTtl.TotalMilliseconds
                        : (long)CacheTtl.TotalMilliseconds;
                    long updatedAtMs = GetDictLong(eDict, "updatedAtMs", GetDictLong(data, "updatedAt", 0));
                    if (updatedAtMs <= 0 || (nowMs - updatedAtMs) >= ttlMs) continue;
                    CachedScoreEntry entry = new CachedScoreEntry();
                    entry.UpdatedAtMs = updatedAtMs;
                    entry.HasReviewFetched = GetDictBool(eDict, "hasReviewFetched");
                    entry.Partial = isPartial;
                    entry.Data = data;
                    cache[kv.Key] = entry;
                }
            }
            catch
            {
                cache.Clear();
            }
        }

        private void StoreCacheEntryLocked(
            string key,
            long updatedAtMs,
            bool hasReviewFetched,
            bool partial,
            Dictionary<string, object> data)
        {
            EnsureCacheLoadedLocked();
            if (cache.Count >= MaxCacheEntries && !cache.ContainsKey(key))
            {
                List<string> expired = new List<string>();
                string oldestKey = null;
                long oldestMs = long.MaxValue;
                foreach (KeyValuePair<string, CachedScoreEntry> kv in cache)
                {
                    long entryTtlMs = kv.Value.Partial
                        ? (long)PartialCacheTtl.TotalMilliseconds
                        : (long)CacheTtl.TotalMilliseconds;
                    if ((updatedAtMs - kv.Value.UpdatedAtMs) >= entryTtlMs)
                    {
                        expired.Add(kv.Key);
                    }
                    else if (kv.Value.UpdatedAtMs < oldestMs)
                    {
                        oldestMs = kv.Value.UpdatedAtMs;
                        oldestKey = kv.Key;
                    }
                }
                for (int i = 0; i < expired.Count; i++) cache.Remove(expired[i]);
                while (cache.Count >= MaxCacheEntries && oldestKey != null)
                {
                    cache.Remove(oldestKey);
                    oldestKey = null;
                    oldestMs = long.MaxValue;
                    foreach (KeyValuePair<string, CachedScoreEntry> kv in cache)
                    {
                        if (kv.Value.UpdatedAtMs < oldestMs)
                        {
                            oldestMs = kv.Value.UpdatedAtMs;
                            oldestKey = kv.Key;
                        }
                    }
                }
            }

            CachedScoreEntry entry = new CachedScoreEntry();
            entry.UpdatedAtMs = updatedAtMs;
            entry.HasReviewFetched = hasReviewFetched;
            entry.Partial = partial;
            entry.Data = CloneData(data, true);
            cache[key] = entry;

            try
            {
                Dictionary<string, object> serializedEntries = new Dictionary<string, object>(cache.Count);
                foreach (KeyValuePair<string, CachedScoreEntry> kv in cache)
                {
                    Dictionary<string, object> item = new Dictionary<string, object>();
                    item["updatedAtMs"] = kv.Value.UpdatedAtMs;
                    item["hasReviewFetched"] = kv.Value.HasReviewFetched;
                    item["partial"] = kv.Value.Partial;
                    item["data"] = kv.Value.Data;
                    serializedEntries[kv.Key] = item;
                }
                Dictionary<string, object> root = new Dictionary<string, object>();
                root["version"] = SchemaVersion;
                root["entries"] = serializedEntries;
                BridgeHelper.AtomicWriteText(cachePath, CreateSerializer().Serialize(root));
            }
            catch
            {
                // Disk cache persistence is best-effort and must not fail live lookups.
            }
        }

        private static Dictionary<string, object> CloneData(Dictionary<string, object> src, bool includeReview)
        {
            Dictionary<string, object> copy = new Dictionary<string, object>();
            if (src == null) return copy;
            copy["version"] = GetDictInt(src, "version", SchemaVersion);
            copy["updatedAt"] = GetDictLong(src, "updatedAt", 0);
            copy["reviewFetched"] = GetDictBool(src, "reviewFetched");
            copy["partial"] = GetDictBool(src, "partial");
            copy["averageScore"] = src.ContainsKey("averageScore") ? src["averageScore"] : null;

            Dictionary<string, object> sitesCopy = new Dictionary<string, object>();
            Dictionary<string, object> srcSites = GetDict(src, "sites");
            if (srcSites != null)
            {
                foreach (KeyValuePair<string, object> kv in srcSites)
                {
                    Dictionary<string, object> sDict = kv.Value as Dictionary<string, object>;
                    if (sDict != null)
                    {
                        sitesCopy[kv.Key] = new Dictionary<string, object>(sDict);
                    }
                }
            }
            copy["sites"] = sitesCopy;

            if (includeReview && src.ContainsKey("review") && src["review"] is Dictionary<string, object>)
            {
                copy["review"] = new Dictionary<string, object>((Dictionary<string, object>)src["review"]);
            }
            else
            {
                copy["review"] = null;
            }
            return copy;
        }

        private void WaitForHostRateLimit(string url)
        {
            if (skipRateLimit || string.IsNullOrEmpty(url)) return;
            string host = GetUrlHost(url);
            if (string.IsNullOrEmpty(host)) return;
            int gapMs = 800;
            if (string.Equals(host, "graphql.anilist.co", StringComparison.OrdinalIgnoreCase)) gapMs = AniListRateGapMs;
            else if (string.Equals(host, "api.mangaupdates.com", StringComparison.OrdinalIgnoreCase)) gapMs = MangaUpdatesRateGapMs;
            else if (string.Equals(host, "api.jikan.moe", StringComparison.OrdinalIgnoreCase)) gapMs = JikanRateGapMs;
            else if (string.Equals(host, "api.mangadex.org", StringComparison.OrdinalIgnoreCase)) gapMs = MangaDexRateGapMs;

            int waitMs = 0;
            lock (HostRateLock)
            {
                DateTime now = DateTime.UtcNow;
                DateTime nextAllowed;
                if (!NextAllowedUtcByHost.TryGetValue(host, out nextAllowed) || nextAllowed <= now)
                {
                    NextAllowedUtcByHost[host] = now.AddMilliseconds(gapMs);
                }
                else
                {
                    waitMs = (int)Math.Ceiling((nextAllowed - now).TotalMilliseconds);
                    NextAllowedUtcByHost[host] = nextAllowed.AddMilliseconds(gapMs);
                }
            }
            if (waitMs > 0) Thread.Sleep(waitMs);
        }

        private Dictionary<string, object> HttpGetJson(string url, out bool transientError, out bool circuitOpen, out string error)
        {
            return SendJsonRequest("GET", url, null, out transientError, out circuitOpen, out error);
        }

        private Dictionary<string, object> HttpPostJson(string url, object bodyObj, out bool transientError, out bool circuitOpen, out string error)
        {
            string jsonBody = CreateSerializer().Serialize(bodyObj);
            return SendJsonRequest("POST", url, jsonBody, out transientError, out circuitOpen, out error);
        }

        private Dictionary<string, object> SendJsonRequest(
            string method,
            string url,
            string jsonBody,
            out bool transientError,
            out bool circuitOpen,
            out string error)
        {
            transientError = false;
            circuitOpen = false;
            error = null;
            string host = GetUrlHost(url);

            if (IsHostCircuitOpen(host, NowUtc()))
            {
                transientError = true;
                circuitOpen = true;
                error = "Upstream host circuit open during cooldown.";
                return null;
            }

            for (int attempt = 0; attempt < 2; attempt++)
            {
                try
                {
                    string raw;
                    if (transport != null)
                    {
                        raw = transport(method, url, jsonBody);
                    }
                    else
                    {
                        WaitForHostRateLimit(url);
                        HttpWebRequest req = (HttpWebRequest)WebRequest.Create(url);
                        req.Method = method;
                        req.UserAgent = UserAgent;
                        req.Accept = "application/json";
                        req.CookieContainer = null;
                        req.Timeout = HttpTimeoutMs;
                        req.ReadWriteTimeout = HttpTimeoutMs;
                        if (method == "POST")
                        {
                            req.ContentType = "application/json; charset=utf-8";
                            byte[] payload = Encoding.UTF8.GetBytes(jsonBody ?? "");
                            req.ContentLength = payload.Length;
                            using (Stream reqStream = req.GetRequestStream())
                            {
                                reqStream.Write(payload, 0, payload.Length);
                            }
                        }
                        using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
                        using (StreamReader sr = new StreamReader(resp.GetResponseStream(), Encoding.UTF8))
                        {
                            raw = sr.ReadToEnd();
                        }
                    }
                    RecordHostSuccess(host);
                    if (string.IsNullOrWhiteSpace(raw)) return null;
                    return CreateSerializer().Deserialize<Dictionary<string, object>>(raw);
                }
                catch (WebException ex)
                {
                    HttpWebResponse hresp = ex.Response as HttpWebResponse;
                    if (hresp != null)
                    {
                        int status = (int)hresp.StatusCode;
                        if (status == 404)
                        {
                            RecordHostSuccess(host);
                            return null;
                        }
                        if (status == 429)
                        {
                            int retrySec = 0;
                            string retryAfter = hresp.Headers != null ? hresp.Headers["Retry-After"] : null;
                            if (attempt == 0 && !skipRateLimit &&
                                int.TryParse((retryAfter ?? "").Trim(), NumberStyles.Integer, CultureInfo.InvariantCulture, out retrySec) &&
                                retrySec > 0 && retrySec <= MaxRetryAfterSeconds)
                            {
                                Thread.Sleep(retrySec * 1000);
                                continue;
                            }
                            RecordHostFailure(host, NowUtc());
                            transientError = true;
                            error = "HTTP 429 rate limited.";
                            return null;
                        }
                        if (status >= 500)
                        {
                            RecordHostFailure(host, NowUtc());
                            transientError = true;
                            error = "HTTP " + status.ToString(CultureInfo.InvariantCulture) + " upstream error.";
                            return null;
                        }
                    }
                    else
                    {
                        RecordHostFailure(host, NowUtc());
                    }
                    transientError = true;
                    error = ex.Message;
                    return null;
                }
                catch (Exception ex)
                {
                    RecordHostFailure(host, NowUtc());
                    transientError = true;
                    error = ex.Message;
                    return null;
                }
            }
            return null;
        }

        private static void AddIfNonEmpty(List<string> list, string val)
        {
            if (!string.IsNullOrWhiteSpace(val)) list.Add(val.Trim());
        }

        private static Dictionary<string, object> GetDict(Dictionary<string, object> dict, string key)
        {
            if (dict == null || !dict.ContainsKey(key)) return null;
            return dict[key] as Dictionary<string, object>;
        }

        private static string GetDictString(Dictionary<string, object> dict, string key)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return "";
            return Convert.ToString(dict[key]) ?? "";
        }

        private static bool GetDictBool(Dictionary<string, object> dict, string key)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return false;
            object val = dict[key];
            if (val is bool) return (bool)val;
            bool parsed;
            return bool.TryParse(Convert.ToString(val, CultureInfo.InvariantCulture), out parsed) && parsed;
        }

        private static int GetDictInt(Dictionary<string, object> dict, string key, int defaultValue)
        {
            long v = GetDictLong(dict, key, defaultValue);
            if (v > int.MaxValue) return int.MaxValue;
            if (v < int.MinValue) return int.MinValue;
            return (int)v;
        }

        private static long GetDictLong(Dictionary<string, object> dict, string key, long defaultValue)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return defaultValue;
            object val = dict[key];
            try
            {
                if (val is long) return (long)val;
                if (val is int) return (int)val;
                if (val is decimal) return (long)Math.Round((decimal)val);
                if (val is double) return (long)Math.Round((double)val);
                long parsed;
                if (long.TryParse(Convert.ToString(val, CultureInfo.InvariantCulture), NumberStyles.Integer, CultureInfo.InvariantCulture, out parsed))
                {
                    return parsed;
                }
            }
            catch { }
            return defaultValue;
        }

        private static double GetDictDouble(Dictionary<string, object> dict, string key, double defaultValue)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return defaultValue;
            object val = dict[key];
            try
            {
                if (val is double) return (double)val;
                if (val is float) return (double)(float)val;
                if (val is decimal) return (double)(decimal)val;
                if (val is int) return (double)(int)val;
                if (val is long) return (double)(long)val;
                double parsed;
                if (double.TryParse(Convert.ToString(val, CultureInfo.InvariantCulture), NumberStyles.Float, CultureInfo.InvariantCulture, out parsed))
                {
                    return parsed;
                }
            }
            catch { }
            return defaultValue;
        }
    }

    class SupabaseLiveService : IDisposable
    {
        public const long ScoreCacheTtlMs = 14L * 24L * 60L * 60L * 1000L;
        public const int BatchChunkSize = 40;
        public const int ReadingPulseThrottleMs = 5000;
        public const int RealtimeSyncCooldownMs = 10000;
        public const int HeartbeatIntervalMs = 30000;
        public const int MinBackoffMs = 2000;
        public const int MaxBackoffMs = 60000;

        private static readonly DateTime UnixEpochUtc = new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc);
        private static readonly Regex NonAsciiAlnumRegex = new Regex("[^a-z0-9]+", RegexOptions.Compiled);

        private readonly object stateLock = new object();
        private readonly string supabaseUrl;
        private readonly string publishableKey;
        private readonly string sessionPath;
        private readonly string deviceIdPath;
        private readonly string localDeviceId;
        private readonly Action onRemotePulseSync;

        private bool sessionLoaded;
        private string accessToken = "";
        private string refreshToken = "";
        private long expiresAtSec;
        private string userId = "";

        private volatile bool disposed;
        private volatile bool liveConnected;
        private CancellationTokenSource loopCts;
        private Thread loopThread;
        private ClientWebSocket activeSocket;
        private Dictionary<string, object> lastRemotePulse;
        private string lastPulseSentAt = "";
        private long lastReadingPulseMs;
        private long lastRealtimeSyncTriggerMs;
        private int heartbeatRef;

        public SupabaseLiveService(Action onRemotePulseSync)
            : this(ResolveConfiguredUrl(), ResolveConfiguredKey(), BridgeHelper.GetSupabaseSessionPath(), BridgeHelper.GetSupabaseDeviceIdPath(), onRemotePulseSync)
        {
        }

        public SupabaseLiveService(
            string supabaseUrl,
            string publishableKey,
            string sessionPath,
            string deviceIdPath,
            Action onRemotePulseSync)
        {
            this.supabaseUrl = (supabaseUrl ?? "").Trim().TrimEnd('/');
            this.publishableKey = (publishableKey ?? "").Trim();
            this.sessionPath = sessionPath ?? BridgeHelper.GetSupabaseSessionPath();
            this.deviceIdPath = deviceIdPath ?? BridgeHelper.GetSupabaseDeviceIdPath();
            this.onRemotePulseSync = onRemotePulseSync;
            this.localDeviceId = LoadOrCreateDeviceId(this.deviceIdPath);
        }

        private static string ResolveConfiguredUrl()
        {
            try
            {
                Dictionary<string, object> cfg = BridgeHelper.LoadConfig();
                if (cfg != null && cfg.ContainsKey("supabaseUrl") && cfg["supabaseUrl"] != null)
                {
                    string ov = Convert.ToString(cfg["supabaseUrl"]).Trim();
                    if (!string.IsNullOrEmpty(ov)) return ov;
                }
            }
            catch { }
            return BuiltInOAuthConfig.SupabaseUrl ?? "";
        }

        private static string ResolveConfiguredKey()
        {
            try
            {
                Dictionary<string, object> cfg = BridgeHelper.LoadConfig();
                if (cfg != null && cfg.ContainsKey("supabasePublishableKey") && cfg["supabasePublishableKey"] != null)
                {
                    string ov = Convert.ToString(cfg["supabasePublishableKey"]).Trim();
                    if (!string.IsNullOrEmpty(ov)) return ov;
                }
            }
            catch { }
            return BuiltInOAuthConfig.SupabasePublishableKey ?? "";
        }

        private static string LoadOrCreateDeviceId(string path)
        {
            try
            {
                if (!string.IsNullOrEmpty(path) && File.Exists(path))
                {
                    string existing = File.ReadAllText(path, Encoding.UTF8).Trim();
                    if (!string.IsNullOrEmpty(existing)) return existing;
                }
            }
            catch { }

            string generated = "win-" + Guid.NewGuid().ToString("N").Substring(0, 16);
            try
            {
                if (!string.IsNullOrEmpty(path))
                {
                    BridgeHelper.AtomicWriteText(path, generated);
                }
            }
            catch { }
            return generated;
        }

        public bool IsConfigured
        {
            get
            {
                return !string.IsNullOrEmpty(supabaseUrl) && !string.IsNullOrEmpty(publishableKey);
            }
        }

        public string LocalDeviceId
        {
            get { return localDeviceId; }
        }

        public static string NormalizeScoreCacheTitleKey(string title)
        {
            if (string.IsNullOrEmpty(title)) return "";
            string normalized;
            try
            {
                normalized = title.Normalize(NormalizationForm.FormKC).ToLowerInvariant();
            }
            catch
            {
                normalized = title.ToLowerInvariant();
            }
            string collapsed = NonAsciiAlnumRegex.Replace(normalized, " ").Trim();
            if (collapsed.Length > 160)
            {
                collapsed = collapsed.Substring(0, 160).Trim();
            }
            return collapsed;
        }

        public static string BuildRealtimeWebSocketUrl(string baseUrl, string apiKey)
        {
            string clean = (baseUrl ?? "").Trim().TrimEnd('/');
            string wsBase;
            if (clean.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
            {
                wsBase = "wss://" + clean.Substring(8);
            }
            else if (clean.StartsWith("http://", StringComparison.OrdinalIgnoreCase))
            {
                wsBase = "ws://" + clean.Substring(7);
            }
            else
            {
                wsBase = "wss://" + clean;
            }
            return wsBase + "/realtime/v1/websocket?apikey=" + Uri.EscapeDataString(apiKey ?? "") + "&vsn=1.0.0";
        }

        public static long ParseIsoToUnixMs(string iso)
        {
            if (string.IsNullOrWhiteSpace(iso)) return 0L;
            DateTime dt;
            if (DateTime.TryParse(
                iso,
                CultureInfo.InvariantCulture,
                DateTimeStyles.AdjustToUniversal | DateTimeStyles.AssumeUniversal,
                out dt))
            {
                return (long)(dt - UnixEpochUtc).TotalMilliseconds;
            }
            return 0L;
        }

        public static Dictionary<string, object> ParseRealtimePulseRecord(string rawJson)
        {
            if (string.IsNullOrWhiteSpace(rawJson)) return null;
            try
            {
                JavaScriptSerializer js = new JavaScriptSerializer();
                Dictionary<string, object> root = js.Deserialize<Dictionary<string, object>>(rawJson);
                if (root == null) return null;
                string evt = GetString(root, "event");
                if (!string.Equals(evt, "postgres_changes", StringComparison.OrdinalIgnoreCase))
                {
                    return null;
                }
                Dictionary<string, object> payload = GetDict(root, "payload");
                if (payload == null) return null;
                Dictionary<string, object> data = GetDict(payload, "data");
                Dictionary<string, object> record = null;
                if (data != null)
                {
                    string changeType = GetString(data, "type");
                    if (string.Equals(changeType, "DELETE", StringComparison.OrdinalIgnoreCase))
                    {
                        return null;
                    }
                    record = GetDict(data, "record");
                }
                if (record == null)
                {
                    record = GetDict(payload, "record");
                }
                if (record == null) return null;
                string deviceId = GetString(record, "device_id");
                if (string.IsNullOrEmpty(deviceId)) return null;
                return new Dictionary<string, object>(record);
            }
            catch
            {
                return null;
            }
        }

        public static bool IsRealtimeJoinOkReply(string rawJson, string expectedRef)
        {
            if (string.IsNullOrWhiteSpace(rawJson)) return false;
            try
            {
                JavaScriptSerializer js = new JavaScriptSerializer();
                Dictionary<string, object> root = js.Deserialize<Dictionary<string, object>>(rawJson);
                if (root == null) return false;
                if (!string.Equals(GetString(root, "event"), "phx_reply", StringComparison.OrdinalIgnoreCase))
                {
                    return false;
                }
                if (!string.Equals(GetString(root, "ref"), expectedRef ?? "1", StringComparison.Ordinal))
                {
                    return false;
                }
                Dictionary<string, object> payload = GetDict(root, "payload");
                return payload != null && string.Equals(GetString(payload, "status"), "ok", StringComparison.OrdinalIgnoreCase);
            }
            catch
            {
                return false;
            }
        }

        public static string BuildInQueryFilter(IList<string> keys, int offset, int count)
        {
            StringBuilder inList = new StringBuilder();
            for (int i = 0; i < count; i++)
            {
                if (i > 0) inList.Append(',');
                inList.Append("%22");
                inList.Append(Uri.EscapeDataString(keys[offset + i]));
                inList.Append("%22");
            }
            return inList.ToString();
        }

        public static Dictionary<string, object> ConvertSupabaseRowToScoreData(
            Dictionary<string, object> row,
            long nowUnixMs,
            out bool isFresh)
        {
            isFresh = false;
            if (row == null) return null;
            string updatedIso = GetString(row, "updated_at");
            long updatedMs = ParseIsoToUnixMs(updatedIso);
            if (updatedMs <= 0L || (nowUnixMs - updatedMs) > ScoreCacheTtlMs || (updatedMs - nowUnixMs) > 86400000L)
            {
                return null;
            }

            Dictionary<string, object> sitesOut = new Dictionary<string, object>();
            Dictionary<string, object> srcSites = GetDict(row, "sites");
            if (srcSites != null)
            {
                foreach (KeyValuePair<string, object> kv in srcSites)
                {
                    Dictionary<string, object> siteDict = kv.Value as Dictionary<string, object>;
                    if (siteDict == null) continue;
                    Dictionary<string, object> copy = new Dictionary<string, object>(siteDict);
                    if (!copy.ContainsKey("remoteId") && copy.ContainsKey("remoteKey") && copy["remoteKey"] != null)
                    {
                        copy["remoteId"] = copy["remoteKey"];
                    }
                    sitesOut[kv.Key] = copy;
                }
            }

            Dictionary<string, object> result = new Dictionary<string, object>();
            int schemaVer = GetInt(row, "schema_version", ReviewScoreService.SchemaVersion);
            result["version"] = schemaVer < ReviewScoreService.SchemaVersion ? ReviewScoreService.SchemaVersion : schemaVer;
            result["updatedAt"] = updatedMs;
            result["reviewFetched"] = GetBool(row, "review_fetched");
            result["partial"] = GetBool(row, "partial");
            result["averageScore"] = row.ContainsKey("average_score") ? row["average_score"] : null;
            result["sites"] = sitesOut;
            result["review"] = row.ContainsKey("review") && row["review"] is Dictionary<string, object>
                ? (object)new Dictionary<string, object>((Dictionary<string, object>)row["review"])
                : null;
            isFresh = true;
            return result;
        }

        public static Dictionary<string, object> ConvertScoreDataToSupabaseItem(
            string title,
            Dictionary<string, object> data)
        {
            string titleKey = NormalizeScoreCacheTitleKey(title);
            if (string.IsNullOrEmpty(titleKey) || data == null) return null;

            Dictionary<string, object> sitesOut = new Dictionary<string, object>();
            Dictionary<string, object> srcSites = GetDict(data, "sites");
            if (srcSites != null)
            {
                foreach (KeyValuePair<string, object> kv in srcSites)
                {
                    Dictionary<string, object> s = kv.Value as Dictionary<string, object>;
                    if (s == null) continue;
                    Dictionary<string, object> clean = new Dictionary<string, object>();
                    if (s.ContainsKey("score") && s["score"] != null) clean["score"] = s["score"];
                    if (s.ContainsKey("rawScore") && s["rawScore"] != null) clean["rawScore"] = s["rawScore"];
                    if (s.ContainsKey("scale") && s["scale"] != null) clean["scale"] = s["scale"];
                    if (s.ContainsKey("votes") && s["votes"] != null) clean["votes"] = s["votes"];
                    if (s.ContainsKey("url") && s["url"] != null) clean["url"] = s["url"];
                    if (s.ContainsKey("remoteId") && s["remoteId"] != null)
                    {
                        string ridStr = Convert.ToString(s["remoteId"], CultureInfo.InvariantCulture).Trim();
                        int ridInt;
                        if (int.TryParse(ridStr, NumberStyles.Integer, CultureInfo.InvariantCulture, out ridInt) && ridInt > 0)
                        {
                            clean["remoteId"] = ridInt;
                        }
                        else if (ridStr.Length > 0 && ridStr.Length <= 128)
                        {
                            clean["remoteKey"] = ridStr;
                        }
                    }
                    sitesOut[kv.Key] = clean;
                }
            }

            Dictionary<string, object> reviewOut = null;
            Dictionary<string, object> srcReview = GetDict(data, "review");
            if (srcReview != null)
            {
                string summary = GetString(srcReview, "summary").Trim();
                if (summary.Length > 0)
                {
                    reviewOut = new Dictionary<string, object>();
                    string srcName = GetString(srcReview, "source").Trim();
                    reviewOut["source"] = srcName.Length > 0 ? srcName : "AniList";
                    reviewOut["summary"] = summary.Length > 1200 ? summary.Substring(0, 1200) : summary;
                    if (srcReview.ContainsKey("rating") && srcReview["rating"] != null) reviewOut["rating"] = srcReview["rating"];
                    string author = GetString(srcReview, "author").Trim();
                    if (author.Length > 0) reviewOut["author"] = author;
                    string revUrl = GetString(srcReview, "url").Trim();
                    if (revUrl.StartsWith("https://", StringComparison.OrdinalIgnoreCase)) reviewOut["url"] = revUrl;
                }
            }

            Dictionary<string, object> item = new Dictionary<string, object>();
            item["title_key"] = titleKey;
            item["display_title"] = title.Trim().Length > 240 ? title.Trim().Substring(0, 240) : title.Trim();
            item["schema_version"] = GetInt(data, "version", ReviewScoreService.SchemaVersion);
            item["average_score"] = data.ContainsKey("averageScore") ? data["averageScore"] : null;
            item["sites"] = sitesOut;
            item["review"] = reviewOut;
            item["review_fetched"] = GetBool(data, "reviewFetched");
            item["partial"] = GetBool(data, "partial");
            return item;
        }

        public Dictionary<string, object> GetStatusSnapshot()
        {
            Dictionary<string, object> status = new Dictionary<string, object>();
            lock (stateLock)
            {
                status["ok"] = true;
                status["configured"] = IsConfigured;
                status["liveConnected"] = liveConnected;
                status["lastRemotePulse"] = lastRemotePulse != null
                    ? (object)new Dictionary<string, object>(lastRemotePulse)
                    : null;
                status["lastPulseSentAt"] = lastPulseSentAt ?? "";
            }
            return status;
        }

        public void Start()
        {
            if (!IsConfigured || disposed) return;
            lock (stateLock)
            {
                if (loopThread != null && loopThread.IsAlive) return;
                loopCts = new CancellationTokenSource();
                CancellationToken token = loopCts.Token;
                loopThread = new Thread(delegate() { RealtimeLoop(token); });
                loopThread.IsBackground = true;
                loopThread.Name = "TachiMeowmiSupabaseRealtime";
                loopThread.Start();
            }
        }

        public void Stop()
        {
            CancellationTokenSource ctsToCancel = null;
            ClientWebSocket wsToAbort = null;
            lock (stateLock)
            {
                liveConnected = false;
                ctsToCancel = loopCts;
                loopCts = null;
                wsToAbort = activeSocket;
                activeSocket = null;
            }
            if (ctsToCancel != null)
            {
                try { ctsToCancel.Cancel(); } catch { }
            }
            if (wsToAbort != null)
            {
                try { wsToAbort.Abort(); } catch { }
                try { wsToAbort.Dispose(); } catch { }
            }
            if (ctsToCancel != null)
            {
                try { ctsToCancel.Dispose(); } catch { }
            }
        }

        public void ClearSession()
        {
            lock (stateLock)
            {
                sessionLoaded = true;
                accessToken = "";
                refreshToken = "";
                expiresAtSec = 0L;
                userId = "";
                lastRemotePulse = null;
                lastPulseSentAt = "";
            }
            try
            {
                if (!string.IsNullOrEmpty(sessionPath) && File.Exists(sessionPath))
                {
                    File.Delete(sessionPath);
                }
            }
            catch { }
            Stop();
        }

        private void EnsureSessionLoadedLocked()
        {
            if (sessionLoaded) return;
            sessionLoaded = true;
            if (string.IsNullOrEmpty(sessionPath) || !File.Exists(sessionPath)) return;
            try
            {
                string raw = File.ReadAllText(sessionPath, Encoding.UTF8);
                JavaScriptSerializer js = new JavaScriptSerializer();
                Dictionary<string, object> parsed = js.Deserialize<Dictionary<string, object>>(raw);
                if (parsed == null) return;
                accessToken = GetString(parsed, "access_token");
                refreshToken = GetString(parsed, "refresh_token");
                expiresAtSec = GetLong(parsed, "expires_at", 0L);
                userId = GetString(parsed, "user_id");
            }
            catch
            {
                accessToken = "";
                refreshToken = "";
                expiresAtSec = 0L;
                userId = "";
            }
        }

        private void SaveSessionLocked(string newAccess, string newRefresh, long newExpiresAt, string newUserId)
        {
            accessToken = newAccess ?? "";
            refreshToken = newRefresh ?? "";
            expiresAtSec = newExpiresAt;
            userId = newUserId ?? "";
            sessionLoaded = true;
            if (string.IsNullOrEmpty(sessionPath)) return;
            try
            {
                Dictionary<string, object> doc = new Dictionary<string, object>();
                doc["access_token"] = accessToken;
                doc["refresh_token"] = refreshToken;
                doc["expires_at"] = expiresAtSec;
                doc["user_id"] = userId;
                JavaScriptSerializer js = new JavaScriptSerializer();
                BridgeHelper.AtomicWriteText(sessionPath, js.Serialize(doc));
            }
            catch { }
        }

        public string EnsureValidAccessToken(out string resolvedUserId)
        {
            resolvedUserId = "";
            if (!IsConfigured || disposed) return null;

            long nowSec = (long)(DateTime.UtcNow - UnixEpochUtc).TotalSeconds;
            string currentRefresh;
            lock (stateLock)
            {
                EnsureSessionLoadedLocked();
                if (!string.IsNullOrEmpty(accessToken) && !string.IsNullOrEmpty(userId) && (nowSec + 60L) < expiresAtSec)
                {
                    resolvedUserId = userId;
                    return accessToken;
                }
                currentRefresh = refreshToken;
            }

            if (!string.IsNullOrEmpty(currentRefresh))
            {
                Dictionary<string, object> refreshBody = new Dictionary<string, object>();
                refreshBody["refresh_token"] = currentRefresh;
                string refreshJson = SendHttpJson(
                    "POST",
                    supabaseUrl + "/auth/v1/token?grant_type=refresh_token",
                    refreshBody,
                    null,
                    null,
                    8000);
                if (!string.IsNullOrEmpty(refreshJson))
                {
                    try
                    {
                        JavaScriptSerializer js = new JavaScriptSerializer();
                        Dictionary<string, object> resp = js.Deserialize<Dictionary<string, object>>(refreshJson);
                        string nextAccess = GetString(resp, "access_token");
                        string nextRefresh = GetString(resp, "refresh_token");
                        long nextExpires = GetLong(resp, "expires_at", nowSec + 3600L);
                        string nextUserId = GetString(resp, "user_id");
                        if (string.IsNullOrEmpty(nextUserId))
                        {
                            Dictionary<string, object> userObj = GetDict(resp, "user");
                            if (userObj != null) nextUserId = GetString(userObj, "id");
                        }
                        if (!string.IsNullOrEmpty(nextAccess))
                        {
                            lock (stateLock)
                            {
                                if (string.IsNullOrEmpty(nextUserId)) nextUserId = userId;
                                if (string.IsNullOrEmpty(nextRefresh)) nextRefresh = currentRefresh;
                                SaveSessionLocked(nextAccess, nextRefresh, nextExpires, nextUserId);
                                resolvedUserId = nextUserId;
                            }
                            return nextAccess;
                        }
                    }
                    catch { }
                }
            }

            Dictionary<string, object> tokens = BridgeHelper.LoadTokensDict();
            if (tokens == null) return null;
            string googleAccessToken = GetString(tokens, "access_token");
            if (string.IsNullOrEmpty(googleAccessToken))
            {
                googleAccessToken = GetString(tokens, "token");
            }
            if (string.IsNullOrEmpty(googleAccessToken)) return null;

            Dictionary<string, object> exBody = new Dictionary<string, object>();
            exBody["googleAccessToken"] = googleAccessToken;
            string exJson = SendHttpJson(
                "POST",
                supabaseUrl + "/functions/v1/meowmi-sync-auth",
                exBody,
                null,
                null,
                10000);
            if (string.IsNullOrEmpty(exJson)) return null;

            try
            {
                JavaScriptSerializer js = new JavaScriptSerializer();
                Dictionary<string, object> resp = js.Deserialize<Dictionary<string, object>>(exJson);
                if (resp == null) return null;
                string nextAccess = GetString(resp, "access_token");
                string nextRefresh = GetString(resp, "refresh_token");
                long nextExpires = GetLong(resp, "expires_at", nowSec + 3600L);
                string nextUserId = GetString(resp, "user_id");
                if (string.IsNullOrEmpty(nextAccess) || string.IsNullOrEmpty(nextUserId)) return null;
                lock (stateLock)
                {
                    SaveSessionLocked(nextAccess, nextRefresh, nextExpires, nextUserId);
                    resolvedUserId = nextUserId;
                }
                return nextAccess;
            }
            catch
            {
                return null;
            }
        }

        public Dictionary<string, object> FetchCachedScoresBatch(IEnumerable<string> titles)
        {
            Dictionary<string, object> hits = new Dictionary<string, object>(StringComparer.Ordinal);
            if (!IsConfigured || titles == null || disposed) return hits;

            List<string> uniqueKeys = new List<string>();
            HashSet<string> seen = new HashSet<string>(StringComparer.Ordinal);
            foreach (string raw in titles)
            {
                string key = NormalizeScoreCacheTitleKey(raw);
                if (key.Length == 0 || !seen.Add(key)) continue;
                uniqueKeys.Add(key);
            }
            if (uniqueKeys.Count == 0) return hits;

            string uid;
            string bearer = EnsureValidAccessToken(out uid);
            if (string.IsNullOrEmpty(bearer)) bearer = publishableKey;
            long nowUnixMs = (long)(DateTime.UtcNow - UnixEpochUtc).TotalMilliseconds;
            JavaScriptSerializer js = new JavaScriptSerializer();
            js.MaxJsonLength = 8 * 1024 * 1024;

            for (int offset = 0; offset < uniqueKeys.Count; offset += BatchChunkSize)
            {
                int count = Math.Min(BatchChunkSize, uniqueKeys.Count - offset);
                string inFilter = BuildInQueryFilter(uniqueKeys, offset, count);
                string url = supabaseUrl +
                    "/rest/v1/meowmi_review_score_cache?title_key=in.(" + inFilter +
                    ")&select=title_key,display_title,schema_version,average_score,sites,review,review_fetched,partial,updated_at";
                string rawJson = SendHttpJson("GET", url, null, bearer, null, 8000);
                if (string.IsNullOrEmpty(rawJson)) continue;
                try
                {
                    object parsed = js.DeserializeObject(rawJson);
                    object[] rows = parsed as object[];
                    if (rows == null) continue;
                    for (int r = 0; r < rows.Length; r++)
                    {
                        Dictionary<string, object> row = rows[r] as Dictionary<string, object>;
                        if (row == null) continue;
                        string tk = GetString(row, "title_key");
                        if (string.IsNullOrEmpty(tk)) continue;
                        bool isFresh;
                        Dictionary<string, object> mapped = ConvertSupabaseRowToScoreData(row, nowUnixMs, out isFresh);
                        if (isFresh && mapped != null)
                        {
                            hits[tk] = mapped;
                        }
                    }
                }
                catch { }
            }

            return hits;
        }

        public Dictionary<string, object> FetchCachedScoreSingle(string title)
        {
            string key = NormalizeScoreCacheTitleKey(title);
            if (string.IsNullOrEmpty(key)) return null;
            Dictionary<string, object> hits = FetchCachedScoresBatch(new string[] { title });
            Dictionary<string, object> result = null;
            object raw;
            if (hits != null && hits.TryGetValue(key, out raw))
            {
                result = raw as Dictionary<string, object>;
            }
            return result;
        }

        public void PushScoresAsync(string title, Dictionary<string, object> data)
        {
            if (!IsConfigured || disposed || string.IsNullOrEmpty(title) || data == null) return;
            Dictionary<string, object> item = ConvertScoreDataToSupabaseItem(title, data);
            if (item == null) return;

            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    string uid;
                    string token = EnsureValidAccessToken(out uid);
                    if (string.IsNullOrEmpty(token)) return;
                    Dictionary<string, object> payload = new Dictionary<string, object>();
                    payload["items"] = new object[] { item };
                    SendHttpJson(
                        "POST",
                        supabaseUrl + "/functions/v1/meowmi-score-cache",
                        payload,
                        token,
                        null,
                        8000);
                }
                catch { }
            });
        }

        public void PublishDriveSyncedPulseAsync(long epochMs)
        {
            if (!IsConfigured || disposed) return;
            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    string uid;
                    string token = EnsureValidAccessToken(out uid);
                    if (string.IsNullOrEmpty(token) || string.IsNullOrEmpty(uid)) return;
                    string nowIso = DateTime.UtcNow.ToString("yyyy-MM-ddTHH:mm:ssZ");
                    Dictionary<string, object> pulse = new Dictionary<string, object>();
                    pulse["user_id"] = uid;
                    pulse["device_id"] = localDeviceId;
                    pulse["platform"] = "windows";
                    pulse["event_kind"] = "drive_synced";
                    pulse["drive_synced_at"] = epochMs;
                    pulse["updated_at"] = nowIso;
                    string resp = SendHttpJson(
                        "POST",
                        supabaseUrl + "/rest/v1/meowmi_sync_pulses?on_conflict=user_id,device_id",
                        pulse,
                        token,
                        "resolution=merge-duplicates,return=minimal",
                        6000);
                    if (resp != null)
                    {
                        lock (stateLock) { lastPulseSentAt = nowIso; }
                    }
                }
                catch { }
            });
        }

        public bool PublishReadingPositionPulse(Dictionary<string, object> input)
        {
            if (!IsConfigured || disposed || input == null) return false;
            long nowMs = (long)(DateTime.UtcNow - UnixEpochUtc).TotalMilliseconds;
            lock (stateLock)
            {
                if (lastReadingPulseMs > 0L && (nowMs - lastReadingPulseMs) < ReadingPulseThrottleMs)
                {
                    return false;
                }
                lastReadingPulseMs = nowMs;
            }

            string mangaKey = GetString(input, "manga_key").Trim();
            string mangaTitle = GetString(input, "manga_title").Trim();
            if (mangaKey.Length == 0 && mangaTitle.Length == 0) return false;
            double chapterNumber = GetDouble(input, "chapter_number", 0.0);
            int pageIndex = GetInt(input, "page_index", 0);
            int pageCount = GetInt(input, "page_count", 0);
            if (pageIndex < 0) pageIndex = 0;
            if (pageCount < 0) pageCount = 0;

            ThreadPool.QueueUserWorkItem(delegate
            {
                try
                {
                    string uid;
                    string token = EnsureValidAccessToken(out uid);
                    if (string.IsNullOrEmpty(token) || string.IsNullOrEmpty(uid)) return;
                    string nowIso = DateTime.UtcNow.ToString("yyyy-MM-ddTHH:mm:ssZ");
                    Dictionary<string, object> pulse = new Dictionary<string, object>();
                    pulse["user_id"] = uid;
                    pulse["device_id"] = localDeviceId;
                    pulse["platform"] = "windows";
                    pulse["event_kind"] = "reading_position";
                    pulse["manga_key"] = mangaKey;
                    pulse["manga_title"] = mangaTitle;
                    pulse["chapter_number"] = chapterNumber;
                    pulse["page_index"] = pageIndex;
                    pulse["page_count"] = pageCount;
                    pulse["updated_at"] = nowIso;
                    string resp = SendHttpJson(
                        "POST",
                        supabaseUrl + "/rest/v1/meowmi_sync_pulses?on_conflict=user_id,device_id",
                        pulse,
                        token,
                        "resolution=merge-duplicates,return=minimal",
                        6000);
                    if (resp != null)
                    {
                        lock (stateLock) { lastPulseSentAt = nowIso; }
                    }
                }
                catch { }
            });
            return true;
        }

        private void RealtimeLoop(CancellationToken token)
        {
            int backoffMs = MinBackoffMs;
            while (!disposed && !token.IsCancellationRequested)
            {
                ClientWebSocket ws = null;
                System.Threading.Timer hbTimer = null;
                SemaphoreSlim sendLock = new SemaphoreSlim(1, 1);
                try
                {
                    string uid;
                    string jwt = EnsureValidAccessToken(out uid);
                    if (string.IsNullOrEmpty(jwt))
                    {
                        WaitWithCancel(token, Math.Min(backoffMs, 15000));
                        backoffMs = Math.Min(backoffMs * 2, MaxBackoffMs);
                        continue;
                    }

                    string wsUrl = BuildRealtimeWebSocketUrl(supabaseUrl, publishableKey);
                    ws = new ClientWebSocket();
                    lock (stateLock) { activeSocket = ws; }
                    ws.ConnectAsync(new Uri(wsUrl), token).GetAwaiter().GetResult();

                    // Send phx_join on meowmi_sync_pulses; liveConnected flips true only on ok phx_reply for ref "1".
                    string joinMsg = BuildJoinMessage(jwt);
                    SendWebSocketText(ws, joinMsg, sendLock, token);

                    ClientWebSocket hbSocket = ws;
                    hbTimer = new System.Threading.Timer(delegate
                    {
                        try
                        {
                            if (disposed || token.IsCancellationRequested || hbSocket.State != WebSocketState.Open) return;
                            int nextRef = Interlocked.Increment(ref heartbeatRef);
                            string hb = "{\"topic\":\"phoenix\",\"event\":\"heartbeat\",\"payload\":{},\"ref\":\"" +
                                nextRef.ToString(CultureInfo.InvariantCulture) + "\"}";
                            SendWebSocketText(hbSocket, hb, sendLock, token);
                        }
                        catch { }
                    }, null, HeartbeatIntervalMs, HeartbeatIntervalMs);

                    byte[] buffer = new byte[4096];

                    while (!disposed && !token.IsCancellationRequested && ws.State == WebSocketState.Open)
                    {
                        string frame = ReceiveWebSocketText(ws, buffer, token);
                        if (frame == null) break;

                        if (IsRealtimeJoinOkReply(frame, "1"))
                        {
                            lock (stateLock) { liveConnected = true; }
                            backoffMs = MinBackoffMs;
                            continue;
                        }

                        Dictionary<string, object> remoteRecord = ParseRealtimePulseRecord(frame);
                        if (remoteRecord != null)
                        {
                            string remoteDeviceId = GetString(remoteRecord, "device_id");
                            if (!string.Equals(remoteDeviceId, localDeviceId, StringComparison.Ordinal))
                            {
                                bool shouldSync = false;
                                long pulseNowMs = (long)(DateTime.UtcNow - UnixEpochUtc).TotalMilliseconds;
                                lock (stateLock)
                                {
                                    lastRemotePulse = new Dictionary<string, object>(remoteRecord);
                                    if (lastRealtimeSyncTriggerMs == 0L || (pulseNowMs - lastRealtimeSyncTriggerMs) >= RealtimeSyncCooldownMs)
                                    {
                                        lastRealtimeSyncTriggerMs = pulseNowMs;
                                        shouldSync = true;
                                    }
                                }
                                if (shouldSync && onRemotePulseSync != null)
                                {
                                    try { onRemotePulseSync(); } catch { }
                                }
                            }
                        }
                    }
                }
                catch
                {
                    // Silent reconnect with exponential backoff.
                }
                finally
                {
                    if (hbTimer != null)
                    {
                        try { hbTimer.Dispose(); } catch { }
                    }
                    lock (stateLock)
                    {
                        liveConnected = false;
                        if (activeSocket == ws) activeSocket = null;
                    }
                    if (ws != null)
                    {
                        try { ws.Dispose(); } catch { }
                    }
                    try { sendLock.Dispose(); } catch { }
                }

                if (!disposed && !token.IsCancellationRequested)
                {
                    WaitWithCancel(token, backoffMs);
                    backoffMs = Math.Min(backoffMs * 2, MaxBackoffMs);
                }
            }
        }

        private static string BuildJoinMessage(string accessToken)
        {
            JavaScriptSerializer js = new JavaScriptSerializer();
            Dictionary<string, object> change = new Dictionary<string, object>();
            change["event"] = "*";
            change["schema"] = "public";
            change["table"] = "meowmi_sync_pulses";

            Dictionary<string, object> config = new Dictionary<string, object>();
            config["postgres_changes"] = new object[] { change };

            Dictionary<string, object> payload = new Dictionary<string, object>();
            payload["config"] = config;
            payload["access_token"] = accessToken;

            Dictionary<string, object> msg = new Dictionary<string, object>();
            msg["topic"] = "realtime:public:meowmi_sync_pulses";
            msg["event"] = "phx_join";
            msg["payload"] = payload;
            msg["ref"] = "1";
            return js.Serialize(msg);
        }

        private static void SendWebSocketText(ClientWebSocket ws, string text, SemaphoreSlim sendLock, CancellationToken token)
        {
            byte[] bytes = Encoding.UTF8.GetBytes(text);
            ArraySegment<byte> seg = new ArraySegment<byte>(bytes);
            if (!sendLock.Wait(5000, token)) return;
            try
            {
                if (ws.State == WebSocketState.Open)
                {
                    ws.SendAsync(seg, WebSocketMessageType.Text, true, token).GetAwaiter().GetResult();
                }
            }
            finally
            {
                sendLock.Release();
            }
        }

        private static string ReceiveWebSocketText(ClientWebSocket ws, byte[] buffer, CancellationToken token)
        {
            using (MemoryStream ms = new MemoryStream())
            {
                while (true)
                {
                    ArraySegment<byte> seg = new ArraySegment<byte>(buffer);
                    WebSocketReceiveResult result = ws.ReceiveAsync(seg, token).GetAwaiter().GetResult();
                    if (result.MessageType == WebSocketMessageType.Close)
                    {
                        return null;
                    }
                    if (result.Count > 0)
                    {
                        ms.Write(buffer, 0, result.Count);
                    }
                    if (result.EndOfMessage)
                    {
                        return Encoding.UTF8.GetString(ms.ToArray());
                    }
                }
            }
        }

        private static void WaitWithCancel(CancellationToken token, int delayMs)
        {
            try
            {
                token.WaitHandle.WaitOne(delayMs);
            }
            catch { }
        }

        private string SendHttpJson(
            string method,
            string url,
            object bodyObj,
            string bearerToken,
            string preferHeader,
            int timeoutMs)
        {
            try
            {
                HttpWebRequest req = (HttpWebRequest)WebRequest.Create(url);
                req.Method = method;
                req.Timeout = timeoutMs;
                req.ReadWriteTimeout = timeoutMs;
                req.Accept = "application/json";
                req.Headers.Add("apikey", publishableKey);
                if (!string.IsNullOrEmpty(bearerToken))
                {
                    req.Headers.Add("Authorization", "Bearer " + bearerToken);
                }
                if (!string.IsNullOrEmpty(preferHeader))
                {
                    req.Headers.Add("Prefer", preferHeader);
                }
                if (bodyObj != null)
                {
                    JavaScriptSerializer js = new JavaScriptSerializer();
                    byte[] payload = Encoding.UTF8.GetBytes(js.Serialize(bodyObj));
                    req.ContentType = "application/json; charset=utf-8";
                    req.ContentLength = payload.Length;
                    using (Stream stream = req.GetRequestStream())
                    {
                        stream.Write(payload, 0, payload.Length);
                    }
                }
                using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
                {
                    int code = (int)resp.StatusCode;
                    if (code < 200 || code >= 300) return null;
                    using (StreamReader reader = new StreamReader(resp.GetResponseStream(), Encoding.UTF8))
                    {
                        return reader.ReadToEnd();
                    }
                }
            }
            catch
            {
                return null;
            }
        }

        private static Dictionary<string, object> GetDict(Dictionary<string, object> dict, string key)
        {
            if (dict == null || !dict.ContainsKey(key)) return null;
            return dict[key] as Dictionary<string, object>;
        }

        private static string GetString(Dictionary<string, object> dict, string key)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return "";
            return Convert.ToString(dict[key], CultureInfo.InvariantCulture);
        }

        private static bool GetBool(Dictionary<string, object> dict, string key)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return false;
            if (dict[key] is bool) return (bool)dict[key];
            bool parsed;
            return bool.TryParse(Convert.ToString(dict[key], CultureInfo.InvariantCulture), out parsed) && parsed;
        }

        private static int GetInt(Dictionary<string, object> dict, string key, int defaultValue)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return defaultValue;
            try { return Convert.ToInt32(dict[key], CultureInfo.InvariantCulture); }
            catch { return defaultValue; }
        }

        private static long GetLong(Dictionary<string, object> dict, string key, long defaultValue)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return defaultValue;
            try { return Convert.ToInt64(dict[key], CultureInfo.InvariantCulture); }
            catch { return defaultValue; }
        }

        private static double GetDouble(Dictionary<string, object> dict, string key, double defaultValue)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return defaultValue;
            try { return Convert.ToDouble(dict[key], CultureInfo.InvariantCulture); }
            catch { return defaultValue; }
        }

        public void Dispose()
        {
            disposed = true;
            Stop();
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
        private readonly VaultService vaultService;
        private readonly SynopsisService synopsisService;
        private readonly TagLookupService tagLookupService;
        private readonly SimilarWorksService similarWorksService;
        private readonly ReviewScoreService reviewScoreService;
        private readonly SupabaseLiveService supabaseService;
        private readonly PanelBookmarkStore bookmarkStore;
        private readonly MangaDexService mangaDexService;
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
            : this(prefix, sessionToken, syncService, updateService, driveService, null)
        {
        }

        public SyncHttpServer(
            string prefix,
            string sessionToken,
            SyncService syncService,
            AppUpdateService updateService,
            DriveLibraryService driveService,
            SupabaseLiveService supabaseService)
        {
            this.prefix = prefix;
            this.sessionToken = sessionToken;
            this.syncService = syncService;
            this.updateService = updateService;
            this.driveService = driveService;
            this.supabaseService = supabaseService;
            this.vaultService = (syncService != null && syncService.Vault != null) ? syncService.Vault : new VaultService();
            this.synopsisService = new SynopsisService();
            this.tagLookupService = new TagLookupService();
            this.similarWorksService = new SimilarWorksService();
            this.reviewScoreService = new ReviewScoreService();
            if (this.supabaseService != null)
            {
                this.reviewScoreService.SetSupabaseService(this.supabaseService);
            }
            this.bookmarkStore = new PanelBookmarkStore();
            // MangaDex asks apps to name themselves honestly, so this is not a browser-like identity.
            this.mangaDexService = new MangaDexService(
                Path.Combine(BridgeHelper.GetRootDataDir(), "mangadex-account.dat"),
                MangaDexService.CreateWebTransport("TachiMeowmi/" + Program.AppVersion + " (Windows manga reader)"),
                MangaDexService.DefaultRequestGapMs);
            this.serializer.MaxJsonLength = 8 * 1024 * 1024;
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
                Dictionary<string, object> snapshot = syncService.GetStatusSnapshot();
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = true;
                payload["status"] = snapshot;
                if (snapshot != null && snapshot.ContainsKey("backupStatus"))
                {
                    payload["backupStatus"] = snapshot["backupStatus"];
                }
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

            if (method == "POST" && path == "/sync/confirm-removal")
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

                string token = body.ContainsKey("token") && body["token"] != null
                    ? Convert.ToString(body["token"]).Trim() : "";
                string action = body.ContainsKey("action") && body["action"] != null
                    ? Convert.ToString(body["action"]).Trim().ToLowerInvariant() : "";

                if (action == "cancel")
                {
                    BridgeHelper.DeletePendingRemovalReview();
                    Dictionary<string, object> cancelPayload = new Dictionary<string, object>();
                    cancelPayload["ok"] = true;
                    cancelPayload["status"] = syncService.GetStatusSnapshot();
                    WriteJson(resp, 200, cancelPayload);
                    return;
                }

                if (action == "confirm")
                {
                    Dictionary<string, object> pending = BridgeHelper.LoadPendingRemovalReview();
                    string pendingToken = (pending != null && pending.ContainsKey("token") && pending["token"] != null)
                        ? Convert.ToString(pending["token"]).Trim() : "";
                    if (token.Length == 0 || pendingToken.Length == 0 ||
                        !VaultService.ConstantTimeEquals(token, pendingToken))
                    {
                        Dictionary<string, object> mismatch = new Dictionary<string, object>();
                        mismatch["ok"] = false;
                        mismatch["code"] = "REVIEW_TOKEN_MISMATCH";
                        mismatch["error"] = "Removal review token is missing or no longer matches the pending review.";
                        mismatch["status"] = syncService.GetStatusSnapshot();
                        WriteJson(resp, 409, mismatch);
                        return;
                    }

                    SyncCommandResult res = syncService.RunBridgeCommand("sync", token);
                    Dictionary<string, object> confirmPayload = new Dictionary<string, object>();
                    confirmPayload["ok"] = res.Ok;
                    if (!res.Ok && !string.IsNullOrEmpty(res.Code)) confirmPayload["code"] = res.Code;
                    if (!res.Ok) confirmPayload["error"] = res.Error;
                    confirmPayload["summary"] = res.Summary ?? "";
                    confirmPayload["status"] = res.Status;
                    WriteJson(resp, res.HttpStatus, confirmPayload);
                    return;
                }

                Dictionary<string, object> badAction = new Dictionary<string, object>();
                badAction["ok"] = false;
                badAction["code"] = "INVALID_REQUEST";
                badAction["error"] = "Expected 'action' to be 'confirm' or 'cancel'.";
                badAction["status"] = syncService.GetStatusSnapshot();
                WriteJson(resp, 400, badAction);
                return;
            }

            // ACCT-003 MangaDex Follows. Reached only after the origin and token checks above.
            if (path.StartsWith("/mangadex/", StringComparison.Ordinal))
            {
                HandleMangaDex(req, resp, method, path);
                return;
            }

            if (method == "GET" && path == "/vault/status")
            {
                Dictionary<string, object> payload = new Dictionary<string, object>();
                Dictionary<string, object> status = vaultService.GetStatus();
                bool verified = (bool)status["visibilityVerified"];
                payload["ok"] = verified;
                if (verified) payload["vault"] = status;
                else payload["error"] = "Could not verify Vault visibility. Retry after sync.";
                WriteJson(resp, 200, payload);
                return;
            }

            if (method == "POST" && path == "/vault/setup")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                if (body == null)
                {
                    WriteError(resp, 400, "INVALID_JSON", "Invalid JSON payload.");
                    return;
                }
                string pin = body.ContainsKey("pin") && body["pin"] != null
                    ? Convert.ToString(body["pin"]) : "";
                bool caveat = body.ContainsKey("acceptedLocalDbCaveat") &&
                    body["acceptedLocalDbCaveat"] is bool &&
                    (bool)body["acceptedLocalDbCaveat"];
                int httpStatus;
                string code;
                string errMsg;
                Dictionary<string, object> vaultSnap = vaultService.Setup(pin, caveat, out httpStatus, out code, out errMsg);
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = (httpStatus == 200);
                if (httpStatus != 200)
                {
                    if (!string.IsNullOrEmpty(code)) payload["code"] = code;
                    payload["error"] = errMsg ?? "Could not set up Vault.";
                }
                payload["vault"] = vaultSnap;
                WriteJson(resp, httpStatus, payload);
                return;
            }

            if (method == "POST" && path == "/vault/unlock")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                if (body == null)
                {
                    WriteError(resp, 400, "INVALID_JSON", "Invalid JSON payload.");
                    return;
                }
                string pin = body.ContainsKey("pin") && body["pin"] != null
                    ? Convert.ToString(body["pin"]) : "";
                int httpStatus;
                string code;
                string errMsg;
                Dictionary<string, object> vaultSnap = vaultService.Unlock(pin, out httpStatus, out code, out errMsg);
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = (httpStatus == 200);
                if (httpStatus != 200)
                {
                    if (!string.IsNullOrEmpty(code)) payload["code"] = code;
                    payload["error"] = errMsg ?? "Incorrect Vault PIN.";
                }
                payload["vault"] = vaultSnap;
                WriteJson(resp, httpStatus, payload);
                return;
            }

            if (method == "POST" && path == "/vault/lock")
            {
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = true;
                payload["vault"] = vaultService.Lock();
                WriteJson(resp, 200, payload);
                return;
            }

            if (method == "POST" && path == "/vault/disable")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                if (body == null)
                {
                    WriteError(resp, 400, "INVALID_JSON", "Invalid JSON payload.");
                    return;
                }
                string pin = body.ContainsKey("pin") && body["pin"] != null
                    ? Convert.ToString(body["pin"]) : "";
                int httpStatus;
                string code;
                string errMsg;
                Dictionary<string, object> vaultSnap = vaultService.Disable(pin, out httpStatus, out code, out errMsg);
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = (httpStatus == 200);
                if (httpStatus != 200)
                {
                    if (!string.IsNullOrEmpty(code)) payload["code"] = code;
                    payload["error"] = errMsg ?? "Could not disable Vault.";
                }
                payload["vault"] = vaultSnap;
                WriteJson(resp, httpStatus, payload);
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
                int? autoSyncIntervalMinutes = null;
                bool? autoSynopsisEnabled = null;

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
                if (body.ContainsKey("autoSyncIntervalMinutes") && body["autoSyncIntervalMinutes"] != null)
                {
                    int parsedInterval;
                    if (!TryGetInt(body["autoSyncIntervalMinutes"], out parsedInterval))
                    {
                        Dictionary<string, object> bad = new Dictionary<string, object>();
                        bad["ok"] = false;
                        bad["code"] = "INVALID_JSON";
                        bad["error"] = "Expected integer field 'autoSyncIntervalMinutes'.";
                        bad["status"] = syncService.GetStatusSnapshot();
                        WriteJson(resp, 400, bad);
                        return;
                    }
                    autoSyncIntervalMinutes = parsedInterval;
                }
                if (body.ContainsKey("autoSynopsisEnabled") && body["autoSynopsisEnabled"] != null)
                {
                    if (!(body["autoSynopsisEnabled"] is bool))
                    {
                        Dictionary<string, object> bad = new Dictionary<string, object>();
                        bad["ok"] = false;
                        bad["code"] = "INVALID_JSON";
                        bad["error"] = "Expected boolean field 'autoSynopsisEnabled'.";
                        bad["status"] = syncService.GetStatusSnapshot();
                        WriteJson(resp, 400, bad);
                        return;
                    }
                    autoSynopsisEnabled = (bool)body["autoSynopsisEnabled"];
                }

                SyncCommandResult res = syncService.UpdateSyncSettings(
                    backupChapters,
                    deleteOnLocalDelete,
                    autoSyncIntervalMinutes,
                    autoSynopsisEnabled);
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
                string mangaKey = body.ContainsKey("mangaKey") && body["mangaKey"] != null
                    ? Convert.ToString(body["mangaKey"]) : "";

                if (string.IsNullOrWhiteSpace(fileId) && string.IsNullOrWhiteSpace(chapterHash))
                {
                    WriteError(resp, 400, "INVALID_REQUEST", "Expected 'fileId' or 'chapterHash'.");
                    return;
                }

                try
                {
                    bool trashed = driveService.TrashChapter(fileId, chapterHash, mangaKey);
                    Dictionary<string, object> payload = new Dictionary<string, object>();
                    payload["ok"] = true;
                    payload["trashed"] = trashed;
                    payload["deleted"] = trashed;
                    WriteJson(resp, 200, payload);
                    return;
                }
                catch (UnauthorizedAccessException ex)
                {
                    WriteError(resp, 403, "DRIVE_DENIED", ex.Message);
                    return;
                }
                catch (InvalidDataException ex)
                {
                    WriteError(resp, 409, "DRIVE_METADATA_MISMATCH", ex.Message);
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

            if (method == "GET" && path == "/drive/backup/status")
            {
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = true;
                payload["backup"] = syncService.GetBackupStatusSnapshot();
                WriteJson(resp, 200, payload);
                return;
            }

            if (method == "POST" && path == "/drive/backup/all")
            {
                int httpStatus;
                string code;
                string errMsg;
                Dictionary<string, object> backupSnap;
                bool started = syncService.StartBackupAll(out httpStatus, out code, out errMsg, out backupSnap);
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = started;
                if (!started)
                {
                    if (!string.IsNullOrEmpty(code)) payload["code"] = code;
                    payload["error"] = errMsg ?? "Could not start backup.";
                }
                payload["backup"] = backupSnap;
                WriteJson(resp, httpStatus, payload);
                return;
            }

            if (method == "GET" && path == "/synopsis/lookup")
            {
                string title = GetQueryValue(query, "title");
                int malId = 0;
                long muId = 0;
                int parsedMalId;
                if (int.TryParse(GetQueryValue(query, "malId"), NumberStyles.Integer, CultureInfo.InvariantCulture, out parsedMalId) && parsedMalId > 0)
                {
                    malId = parsedMalId;
                }
                long parsedMuId;
                if (long.TryParse(GetQueryValue(query, "muId"), NumberStyles.Integer, CultureInfo.InvariantCulture, out parsedMuId) && parsedMuId > 0)
                {
                    muId = parsedMuId;
                }

                Dictionary<string, object> lookupRes = synopsisService.Lookup(title, malId, muId);
                bool ok = lookupRes.ContainsKey("ok") && lookupRes["ok"] is bool && (bool)lookupRes["ok"];
                int statusCode = ok ? 200 : ((malId <= 0 && muId <= 0 && string.IsNullOrWhiteSpace(title)) ? 400 : 502);
                WriteJson(resp, statusCode, lookupRes);
                return;
            }

            if (method == "POST" && path == "/tags/lookup")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                if (body == null)
                {
                    WriteError(resp, 400, "INVALID_JSON", "Invalid JSON payload.");
                    return;
                }
                string title = body.ContainsKey("title") && body["title"] != null
                    ? Convert.ToString(body["title"]).Trim() : "";
                int anilistId = ParsePositiveInt(body, "anilistId");
                int malId = ParsePositiveInt(body, "malId");
                long muId = ParsePositiveLong(body, "muId");

                Dictionary<string, object> lookupRes = tagLookupService.Lookup(title, anilistId, malId, muId);
                bool ok = lookupRes.ContainsKey("ok") && lookupRes["ok"] is bool && (bool)lookupRes["ok"];
                int statusCode = ok ? 200 : ((anilistId <= 0 && malId <= 0 && muId <= 0 && string.IsNullOrWhiteSpace(title)) ? 400 : 502);
                WriteJson(resp, statusCode, lookupRes);
                return;
            }

            if (method == "POST" && path == "/similar/lookup")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                if (body == null)
                {
                    WriteError(resp, 400, "INVALID_JSON", "Invalid JSON payload.");
                    return;
                }
                string title = body.ContainsKey("title") && body["title"] != null
                    ? Convert.ToString(body["title"]).Trim() : "";
                int anilistId = ParsePositiveInt(body, "anilistId");

                if (anilistId <= 0 && string.IsNullOrWhiteSpace(title))
                {
                    Dictionary<string, object> bad = new Dictionary<string, object>();
                    bad["ok"] = false;
                    bad["error"] = "Expected 'title' or 'anilistId'.";
                    WriteJson(resp, 400, bad);
                    return;
                }

                Dictionary<string, object> lookupRes = similarWorksService.Lookup(title, anilistId);
                bool ok = lookupRes.ContainsKey("ok") && lookupRes["ok"] is bool && (bool)lookupRes["ok"];
                int statusCode = ok ? 200 : 502;
                WriteJson(resp, statusCode, lookupRes);
                return;
            }

            if (method == "POST" && path == "/scores/lookup")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                if (body == null)
                {
                    WriteError(resp, 400, "INVALID_JSON", "Invalid JSON payload.");
                    return;
                }
                string title = body.ContainsKey("title") && body["title"] != null
                    ? Convert.ToString(body["title"]).Trim() : "";
                List<string> altTitles = new List<string>();
                if (body.ContainsKey("alternativeTitles") && body["alternativeTitles"] is System.Collections.IEnumerable &&
                    !(body["alternativeTitles"] is string) && !(body["alternativeTitles"] is Dictionary<string, object>))
                {
                    foreach (object a in (System.Collections.IEnumerable)body["alternativeTitles"])
                    {
                        if (a == null) continue;
                        string s = Convert.ToString(a).Trim();
                        if (s.Length > 0) altTitles.Add(s);
                    }
                }
                int malId = ParsePositiveInt(body, "malId");
                int anilistId = ParsePositiveInt(body, "anilistId");
                long mangaUpdatesId = ParsePositiveLong(body, "mangaUpdatesId");
                string mangadexId = body.ContainsKey("mangadexId") && body["mangadexId"] != null
                    ? Convert.ToString(body["mangadexId"]).Trim() : "";
                string sourceUrl = body.ContainsKey("sourceUrl") && body["sourceUrl"] != null
                    ? Convert.ToString(body["sourceUrl"]).Trim() : "";
                bool includeReview = false;
                if (body.ContainsKey("includeReview") && body["includeReview"] != null)
                {
                    if (body["includeReview"] is bool) includeReview = (bool)body["includeReview"];
                    else bool.TryParse(Convert.ToString(body["includeReview"], CultureInfo.InvariantCulture), out includeReview);
                }
                bool forceRefresh = false;
                if (body.ContainsKey("forceRefresh") && body["forceRefresh"] != null)
                {
                    if (body["forceRefresh"] is bool) forceRefresh = (bool)body["forceRefresh"];
                    else bool.TryParse(Convert.ToString(body["forceRefresh"], CultureInfo.InvariantCulture), out forceRefresh);
                }
                bool allowSharedCache = false;
                if (body.ContainsKey("allowSharedCache") && body["allowSharedCache"] != null)
                {
                    if (body["allowSharedCache"] is bool) allowSharedCache = (bool)body["allowSharedCache"];
                    else bool.TryParse(Convert.ToString(body["allowSharedCache"], CultureInfo.InvariantCulture), out allowSharedCache);
                }

                string mangadexUuid = ReviewScoreService.ExtractMangaDexUuid(mangadexId, sourceUrl) ?? "";
                if (anilistId <= 0 && malId <= 0 && mangaUpdatesId <= 0 && mangadexUuid.Length == 0 && string.IsNullOrWhiteSpace(title))
                {
                    WriteError(resp, 400, "INVALID_REQUEST", "Expected 'title' or at least one tracker ID.");
                    return;
                }

                Dictionary<string, object> lookupRes = reviewScoreService.Lookup(
                    title,
                    altTitles,
                    malId,
                    anilistId,
                    mangaUpdatesId,
                    includeReview,
                    mangadexId,
                    sourceUrl,
                    forceRefresh,
                    allowSharedCache);
                bool ok = lookupRes.ContainsKey("ok") && lookupRes["ok"] is bool && (bool)lookupRes["ok"];
                int statusCode = ok ? 200 : 502;
                WriteJson(resp, statusCode, lookupRes);
                return;
            }

            if (method == "POST" && path == "/scores/cache-batch")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                if (body == null)
                {
                    WriteError(resp, 400, "INVALID_JSON", "Invalid JSON payload.");
                    return;
                }
                List<string> titles = new List<string>();
                if (body.ContainsKey("titles") && body["titles"] is System.Collections.IEnumerable &&
                    !(body["titles"] is string) && !(body["titles"] is Dictionary<string, object>))
                {
                    foreach (object item in (System.Collections.IEnumerable)body["titles"])
                    {
                        if (item == null) continue;
                        string s = Convert.ToString(item).Trim();
                        if (s.Length > 0) titles.Add(s);
                    }
                }
                Dictionary<string, object> hits = (supabaseService != null && supabaseService.IsConfigured)
                    ? supabaseService.FetchCachedScoresBatch(titles)
                    : new Dictionary<string, object>();
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = true;
                payload["hits"] = hits;
                WriteJson(resp, 200, payload);
                return;
            }

            if (method == "GET" && path == "/supabase/status")
            {
                Dictionary<string, object> payload = supabaseService != null
                    ? supabaseService.GetStatusSnapshot()
                    : new Dictionary<string, object>();
                if (supabaseService == null)
                {
                    payload["ok"] = true;
                    payload["configured"] = false;
                    payload["liveConnected"] = false;
                    payload["lastRemotePulse"] = null;
                    payload["lastPulseSentAt"] = "";
                }
                WriteJson(resp, 200, payload);
                return;
            }

            if (method == "POST" && path == "/supabase/pulse")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                if (body == null)
                {
                    WriteError(resp, 400, "INVALID_JSON", "Invalid JSON payload.");
                    return;
                }
                bool queued = supabaseService != null && supabaseService.PublishReadingPositionPulse(body);
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = true;
                payload["queued"] = queued;
                WriteJson(resp, 200, payload);
                return;
            }

            if (method == "GET" && path == "/synopsis/get")
            {
                string mangaKey = GetQueryValue(query, "mangaKey");
                Dictionary<string, object> saved = synopsisService.GetSaved(mangaKey);
                WriteJson(resp, 200, saved);
                return;
            }

            if (method == "POST" && path == "/synopsis/save")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                if (body == null)
                {
                    WriteError(resp, 400, "INVALID_JSON", "Invalid JSON payload.");
                    return;
                }
                string mangaKey = body.ContainsKey("mangaKey") && body["mangaKey"] != null
                    ? Convert.ToString(body["mangaKey"]).Trim() : "";
                if (mangaKey.Length == 0)
                {
                    WriteError(resp, 400, "INVALID_REQUEST", "Expected non-empty 'mangaKey'.");
                    return;
                }
                string synopsis = body.ContainsKey("synopsis") && body["synopsis"] != null
                    ? Convert.ToString(body["synopsis"]) : "";
                string source = body.ContainsKey("source") && body["source"] != null
                    ? Convert.ToString(body["source"]) : "";

                synopsisService.Save(mangaKey, synopsis, source);
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = true;
                WriteJson(resp, 200, payload);
                return;
            }

            if (method == "GET" && path == "/bookmarks/panel")
            {
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = true;
                payload["bookmarks"] = bookmarkStore.List();
                WriteJson(resp, 200, payload);
                return;
            }

            if (method == "POST" && path == "/bookmarks/panel")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                if (body == null)
                {
                    WriteError(resp, 400, "INVALID_JSON", "Invalid JSON payload.");
                    return;
                }
                Dictionary<string, object> created = bookmarkStore.Add(body);
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = true;
                payload["bookmark"] = created;
                WriteJson(resp, 200, payload);
                return;
            }

            if (method == "POST" && path == "/bookmarks/panel/delete")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                if (body == null)
                {
                    WriteError(resp, 400, "INVALID_JSON", "Invalid JSON payload.");
                    return;
                }
                string id = body.ContainsKey("id") && body["id"] != null
                    ? Convert.ToString(body["id"]).Trim() : "";
                if (id.Length == 0)
                {
                    WriteError(resp, 400, "INVALID_REQUEST", "Expected non-empty 'id'.");
                    return;
                }
                bookmarkStore.Delete(id);
                Dictionary<string, object> payload = new Dictionary<string, object>();
                payload["ok"] = true;
                WriteJson(resp, 200, payload);
                return;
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

        /// <summary>
        /// The MangaDex Follows routes. Every reply is a short fixed shape: on failure a code and
        /// at most two numbers, never MangaDex's own text, a token, or anything the user typed.
        /// </summary>
        private void HandleMangaDex(HttpListenerRequest req, HttpListenerResponse resp, string method, string path)
        {
            Dictionary<string, object> payload;
            if (method == "GET" && path == "/mangadex/status")
            {
                payload = mangaDexService.GetStatus();
            }
            else if (method == "GET" && path == "/mangadex/library")
            {
                payload = mangaDexService.FetchLibrary();
            }
            else if (method == "POST" && path == "/mangadex/sign-out")
            {
                payload = mangaDexService.SignOut();
            }
            else if (method == "POST" && path == "/mangadex/sign-in")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                if (body == null)
                {
                    WriteError(resp, 400, "INVALID_JSON", "Invalid JSON payload.");
                    return;
                }
                payload = mangaDexService.SignIn(
                    MangaDexBodyText(body, "username"),
                    MangaDexBodyText(body, "password"),
                    MangaDexBodyText(body, "clientId"),
                    MangaDexBodyText(body, "clientSecret"));
            }
            else if (method == "POST" && path == "/mangadex/public-list")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                if (body == null)
                {
                    WriteError(resp, 400, "INVALID_JSON", "Invalid JSON payload.");
                    return;
                }
                payload = mangaDexService.FetchPublicList(MangaDexBodyText(body, "listIdOrUrl"));
                if (IsFailureCode(payload, MangaDexService.CodeInvalidListId))
                {
                    WriteJson(resp, 400, payload);
                    return;
                }
            }
            else if (method == "POST" && path == "/mangadex/public-details")
            {
                Dictionary<string, object> body = ReadJsonBody(req);
                if (body == null)
                {
                    WriteError(resp, 400, "INVALID_JSON", "Invalid JSON payload.");
                    return;
                }
                payload = mangaDexService.FetchPublicDetails(MangaDexBodyStringList(body, "ids"));
            }
            else
            {
                WriteError(resp, 404, "NOT_FOUND", "Endpoint not found.");
                return;
            }
            WriteJson(resp, 200, payload);
        }

        private static bool IsFailureCode(Dictionary<string, object> payload, string expectedCode)
        {
            object code;
            return payload != null && payload.TryGetValue("code", out code) &&
                   string.Equals(code as string, expectedCode, StringComparison.Ordinal);
        }

        private static List<string> MangaDexBodyStringList(Dictionary<string, object> body, string key)
        {
            List<string> result = new List<string>();
            object value;
            if (body == null || !body.TryGetValue(key, out value) || value == null) return result;
            System.Collections.IEnumerable items = value as System.Collections.IEnumerable;
            if (items == null || value is string || value is Dictionary<string, object>) return result;
            foreach (object item in items)
            {
                string text = item as string;
                if (text != null) result.Add(text);
            }
            return result;
        }

        private static string MangaDexBodyText(Dictionary<string, object> body, string key)
        {
            object value;
            if (body == null || !body.TryGetValue(key, out value)) return "";
            string text = value as string;
            return text ?? "";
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

        private static bool TryGetInt(object value, out int result)
        {
            result = 0;
            if (value == null || value is bool) return false;
            try
            {
                if (value is int)
                {
                    result = (int)value;
                    return true;
                }
                if (value is long)
                {
                    long v = (long)value;
                    if (v >= int.MinValue && v <= int.MaxValue) { result = (int)v; return true; }
                    return false;
                }
                if (value is double)
                {
                    double v = (double)value;
                    if (!double.IsNaN(v) && !double.IsInfinity(v) &&
                        v >= int.MinValue && v <= int.MaxValue &&
                        Math.Abs(v - Math.Round(v)) < 0.00001)
                    {
                        result = (int)Math.Round(v);
                        return true;
                    }
                    return false;
                }
                int parsed;
                if (int.TryParse(Convert.ToString(value, CultureInfo.InvariantCulture), NumberStyles.Integer, CultureInfo.InvariantCulture, out parsed))
                {
                    result = parsed;
                    return true;
                }
            }
            catch { }
            return false;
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

        private static int ParsePositiveInt(Dictionary<string, object> dict, string key)
        {
            long v = ParsePositiveLong(dict, key);
            if (v <= 0 || v > int.MaxValue) return 0;
            return (int)v;
        }

        private static long ParsePositiveLong(Dictionary<string, object> dict, string key)
        {
            if (dict == null || !dict.ContainsKey(key) || dict[key] == null) return 0;
            object raw = dict[key];
            try
            {
                if (raw is long) return (long)raw > 0 ? (long)raw : 0;
                if (raw is int) return (int)raw > 0 ? (long)(int)raw : 0;
                if (raw is decimal)
                {
                    long v = (long)Math.Round((decimal)raw);
                    return v > 0 ? v : 0;
                }
                if (raw is double)
                {
                    long v = (long)Math.Round((double)raw);
                    return v > 0 ? v : 0;
                }
                long parsed;
                if (long.TryParse(Convert.ToString(raw, CultureInfo.InvariantCulture).Trim(), NumberStyles.Integer, CultureInfo.InvariantCulture, out parsed) && parsed > 0)
                {
                    return parsed;
                }
            }
            catch { }
            return 0;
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

    class BrandProgressBar : Control
    {
        private readonly Color TrackColor = Color.FromArgb(34, 39, 51);
        private readonly Color FillColor = Color.FromArgb(244, 93, 88);
        private readonly System.Windows.Forms.Timer animTimer;
        private int value;
        private bool indeterminate = true;
        private float marqueePos;

        public BrandProgressBar()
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
        private BrandProgressBar progressBar;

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
                picLogo.Image = AppIconLoader.LargeBitmap(appIcon);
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

            progressBar = new BrandProgressBar();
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
        private readonly ReaderActivation activation;
        private bool externalReader;
        private DesktopReaderHost reader;
        private readonly string suwayomiDir;
        private readonly string baseUrl;
        private readonly Icon appIcon;
        private readonly Action releaseMutex;

        private Control uiMarshal;
        private SplashForm splash;
        private NotifyIcon trayIcon;
        private ToolStripMenuItem updateMenuItem;
        private SyncService syncService;
        private SupabaseLiveService supabaseService;
        private AppUpdateService updateService;
        private DriveLibraryService driveService;
        private SyncHttpServer httpServer;
        private System.Threading.Timer startupUpdateTimer;
        private Process suwayomiProcess;
        private volatile bool isQuitting;

        public LauncherAppContext(Action releaseMutex, ReaderActivation activation, bool external)
        {
            this.activation = activation;
            this.externalReader = external;
            this.releaseMutex = releaseMutex;
            suwayomiDir = BridgeHelper.GetSuwayomiDir();
            baseUrl = BridgeHelper.GetSuwayomiBaseUrl();
            appIcon = AppIconLoader.Load();
            ShellIconRefresh.RunIfExeChanged();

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
            menu.Items.Add("Open in browser", null, delegate { OpenExternalReader(); });
            menu.Items.Add("Sync Now", null, delegate { TriggerTraySync(); });
            updateMenuItem = new ToolStripMenuItem("Check for Updates", null, delegate { TriggerTrayUpdate(); });
            menu.Items.Add(updateMenuItem);
            menu.Items.Add("Quit TachiMeowmi", null, delegate { Quit(); });

            trayIcon = new NotifyIcon();
            trayIcon.Text = "TachiMeowmi";
            trayIcon.Icon = AppIconLoader.Sized(appIcon, SystemInformation.SmallIconSize);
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
                supabaseService = new SupabaseLiveService(delegate
                {
                    if (syncService != null) syncService.TriggerRealtimeSyncIfAllowed();
                });
                syncService.SetSupabaseService(supabaseService);
                updateService = new AppUpdateService(Application.ExecutablePath, RestartWithNewExecutable);
                updateService.StatusChanged += OnUpdateStatusChanged;
                driveService = new DriveLibraryService();

                StartHttpServerWithRetry(sessionToken);
                supabaseService.Start();

                // Write sync-config.json ONLY after httpServer.Start() succeeded.
                BridgeHelper.WriteSyncConfig(suwayomiDir, sessionToken);

                // 5. Start Suwayomi-Server silently with CUSTOM WebUI and wait up to 45s.
                if (BridgeHelper.StopStaleEngines(suwayomiDir) > 0)
                {
                    BridgeHelper.Log("Restarting the manga engine: it started before the installed web UI.");
                }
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
                    activation.Listen(delegate { PostToUi(OpenReader); });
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
                    Program.SyncApiPrefix, sessionToken, syncService, updateService, driveService, supabaseService);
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
                    psi.Arguments = "--wait-pid " + currentPid + (externalReader ? " --external-reader" : "");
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
            if (isQuitting) return;
            if (externalReader || !DesktopReaderHost.IsReaderUrl(baseUrl))
            {
                OpenExternalReader();
                return;
            }
            try
            {
                if (reader == null || reader.IsDisposed)
                {
                    reader = new DesktopReaderHost(baseUrl, BridgeHelper.GetAppDir(), appIcon, ReaderFailed);
                    reader.SaveNotConfirmed += delegate
                    {
                        BridgeHelper.Log("Reader close: the final save was not confirmed.");
                        if (!isQuitting) ShowTrayNotice("Could not confirm your last reading position.", ToolTipIcon.Warning);
                    };
                }
                reader.Reveal();
            }
            catch (Exception ex) { ReaderFailed(ex); }
        }

        private void ReaderFailed(Exception error)
        {
            if (isQuitting || externalReader) return;
            externalReader = true;
            if (reader != null && !reader.IsDisposed) reader.Dispose();
            BridgeHelper.Log("Embedded reader unavailable: " + error.GetType().Name);
            ShowTrayNotice("The embedded reader is unavailable. Opening the browser instead.", ToolTipIcon.Warning);
            OpenExternalReader();
        }

        private void OpenExternalReader()
        {
            if (isQuitting) return;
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

        private async void Quit()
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
            // Keep both loopback servers alive until the last mutation finishes.
            if (reader != null && !reader.IsDisposed)
            {
                await reader.RequestCloseAsync();
            }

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
            if (supabaseService != null)
            {
                supabaseService.Dispose();
                supabaseService = null;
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
