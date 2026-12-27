// Only compiled by build-exe.ps1 -DesktopTest. No normal launcher startup, network,
// live ports, OAuth config, application profile, update, sync or Suwayomi process.
using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.IO.Compression;
using System.Reflection;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;
using Microsoft.Web.WebView2.Core;

namespace TachiMeowmiLauncher
{
    internal static class DesktopReaderTests
    {
        private static int exitCode = 1;

        [STAThread]
        public static int Main()
        {
            DesktopDependencies.Register();
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            using (Control dispatch = new Control())
            {
                IntPtr handle = dispatch.Handle;
                dispatch.BeginInvoke((Action)Run);
                Application.Run();
            }
            return exitCode;
        }

        private static void Check(bool ok, string label)
        {
            if (!ok) throw new InvalidOperationException(label);
            Console.WriteLine("PASS " + label);
        }

        private static async void Run()
        {
            try
            {
                string root = Path.Combine(Path.GetDirectoryName(Application.ExecutablePath),
                    "fixture-" + Guid.NewGuid().ToString("N"));
                Console.WriteLine("Disposable profile root: " + root);
                Check(string.IsNullOrEmpty(BuiltInOAuthConfig.DesktopClientId) &&
                    string.IsNullOrEmpty(BuiltInOAuthConfig.DesktopClientSecret), "no embedded OAuth");
                Check(DesktopReaderHost.IsReaderUrl(Program.SuwayomiUrl) &&
                    !DesktopReaderHost.IsReaderUrl("https://example.org/") &&
                    !DesktopReaderHost.IsReaderUrl("file:///C:/dummy"), "only local reader URLs embedded");
                string name = "Local\\TachiMeowmi.Test." + Guid.NewGuid().ToString("N");
                using (ReaderActivation owner = new ReaderActivation(name))
                using (ReaderActivation second = new ReaderActivation(name))
                using (AutoResetEvent received = new AutoResetEvent(false))
                {
                    second.Send();
                    owner.Listen(delegate { received.Set(); });
                    Check(received.WaitOne(2000), "second-launch signal survives startup");
                }
                await Exercise(root, false);
                await Exercise(root, true);
                await CheckFailure(root);
                exitCode = 0;
            }
            catch (Exception ex)
            {
                Console.Error.WriteLine(ex.ToString());
            }
            finally { Application.ExitThread(); }
        }

        private static async Task CheckFailure(string root)
        {
            var failure = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
            using (var form = new DesktopReaderHost("http://127.0.0.1:47983/", root, SystemIcons.Application,
                delegate(Exception error) { failure.TrySetResult(error.Message == "fixture-init"); }))
            {
                form.ShowInTaskbar = false;
                form.Opacity = 0;
                form.ConfigureFixture = delegate { throw new InvalidOperationException("fixture-init"); };
                form.Show();
                Check(await Task.WhenAny(failure.Task, Task.Delay(12000)) == failure.Task &&
                    failure.Task.Result && form.IsDisposed, "failed initialization disposes window and invokes fallback");
            }
        }

        private const string Fixture = @"<!doctype html><div id='stage'></div><script type='module'>
            import {api} from '/js/graphql.js';
            import {store} from '/js/state.js';
            import {renderReaderView} from '/js/views/reader.js';
            const send = s => window.chrome.webview.postMessage(s);
            try {
                window.fetch = () => { throw Error('no live calls'); };
                store.getReaderPrefs = () => ({mode:'paged-ltr'});
                store.getAppSettings = () => ({incognitoMode:false});
                api.getManga = async () => ({title:'Fixture',chapters:[{id:7,name:'Demo',isDownloaded:true}]});
                api.fetchChapterPages = async () => ({pages:Array(10).fill('data:image/gif;base64,R0lGODlhAQABAAD/ACwAAAAAAQABAAACADs=')});
                api.updateChapter = async (id, patch) => {
                    await new Promise(resolve => setTimeout(resolve, 60));
                    send('write:' + id + ':' + patch.lastPageRead + ':' + !!patch.isRead);
                };
                await renderReaderView(document.querySelector('#stage'), {mangaId:1,chapterId:7});
                const s = document.querySelector('#reader-scrubber');
                s.value = '6';
                s.dispatchEvent(new Event('input'));
                send('ready');
            } catch (error) { send('error:' + error.message); }
        </script>";

        private static string Asset(string path)
        {
            using (Stream resource = Assembly.GetExecutingAssembly().GetManifestResourceStream(Program.WebUiZipResource))
            using (ZipArchive zip = new ZipArchive(resource, ZipArchiveMode.Read))
            {
                ZipArchiveEntry entry = zip.GetEntry(path);
                if (entry == null || path.StartsWith("tests/")) throw new InvalidDataException(path);
                using (StreamReader reader = new StreamReader(entry.Open())) return reader.ReadToEnd();
            }
        }

        private static async Task Exercise(string root, bool silent)
        {
            const string origin = "http://127.0.0.1:47983/";
            var ready = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
            int writes = 0;
            int warnings = 0;
            using (var form = new DesktopReaderHost(origin, root, SystemIcons.Application,
                delegate(Exception error) { ready.TrySetException(error); }))
            {
                form.ShowInTaskbar = false;
                form.Opacity = 0;
                form.SaveNotConfirmed += delegate { warnings++; };
                form.ConfigureFixture = delegate(CoreWebView2 core)
                {
                    core.AddWebResourceRequestedFilter("*", CoreWebView2WebResourceContext.All);
                    core.WebResourceRequested += delegate(object sender, CoreWebView2WebResourceRequestedEventArgs args)
                    {
                        string path = new Uri(args.Request.Uri).AbsolutePath;
                        string type = "text/html";
                        string body = "";
                        if (path == "/") body = silent
                            ? "<script>window.chrome.webview.postMessage('ready')</script>" : Fixture;
                        else if (path == "/js/graphql.js" || path == "/js/state.js" || path == "/js/views/reader.js")
                        {
                            type = "text/javascript";
                            body = Asset(path.Substring(1));
                        }
                        args.Response = core.Environment.CreateWebResourceResponse(
                            new MemoryStream(Encoding.UTF8.GetBytes(body)), 200, "OK",
                            "Content-Type: " + type + "; charset=utf-8\r\nCache-Control: no-store");
                    };
                    core.WebMessageReceived += delegate(object sender, CoreWebView2WebMessageReceivedEventArgs args)
                    {
                        string message = args.TryGetWebMessageAsString();
                        if (message == "ready") ready.TrySetResult(true);
                        if (message == "write:7:5:false") writes++;
                        if (message.StartsWith("error:")) ready.TrySetException(new Exception(message));
                    };
                };
                Check(form.SameOrigin(origin + "#home") && !form.SameOrigin("http://127.0.0.1:47984/"),
                    "reject wrong-origin replies");
                form.Show();
                if (await Task.WhenAny(ready.Task, Task.Delay(20000)) != ready.Task)
                    throw new TimeoutException("WebView2 fixture did not load");
                await ready.Task;
                IntPtr first = form.Handle;
                form.Reveal();
                Check(first == form.Handle, "reopen uses the existing form");
                Stopwatch elapsed = Stopwatch.StartNew();
                if (!silent) form.Close();
                Task<bool> closing = form.RequestCloseAsync();
                Check(ReferenceEquals(closing, form.RequestCloseAsync()), "coalesce close and tray Quit");
                bool saved = await closing;
                Check(form.IsDisposed, "window disposed");
                if (silent) Check(!saved && warnings == 1 && elapsed.ElapsedMilliseconds >= 1600 &&
                    elapsed.ElapsedMilliseconds < 4000, "unresponsive WebUI times out with one warning");
                else Check(saved && writes == 1 && warnings == 0, "real WebView2 flush: page 6 saved once before close");
            }
        }
    }
}
