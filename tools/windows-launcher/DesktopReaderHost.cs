using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Reflection;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace TachiMeowmiLauncher
{
    // Keep the fallback path usable even on machines without the WebView2 Runtime.
    internal static class DesktopDependencies
    {
        public static void Register()
        {
            AppDomain.CurrentDomain.AssemblyResolve += delegate(object sender, ResolveEventArgs args)
            {
                string name = new AssemblyName(args.Name).Name;
                if (name != "Microsoft.Web.WebView2.Core" && name != "Microsoft.Web.WebView2.WinForms")
                    return null;
                return Assembly.Load(ReadResource(name + ".dll"));
            };
        }

        private static byte[] ReadResource(string name)
        {
            using (Stream resource = typeof(DesktopDependencies).Assembly.GetManifestResourceStream("Desktop." + name))
            using (MemoryStream buffer = new MemoryStream())
            {
                if (resource == null) throw new FileNotFoundException(name);
                resource.CopyTo(buffer);
                return buffer.ToArray();
            }
        }

        public static string PrepareLoader(string appDir)
        {
            string version = typeof(CoreWebView2Environment).Assembly.GetName().Version.ToString();
            string dir = Path.Combine(appDir, "webview2-sdk", version);
            Directory.CreateDirectory(dir);
            foreach (string name in new[] { "WebView2Loader.dll", "LICENSE.txt", "NOTICE.txt" })
            {
                string path = Path.Combine(dir, name);
                byte[] bytes = ReadResource(name);
                if (File.Exists(path) && System.Linq.Enumerable.SequenceEqual(File.ReadAllBytes(path), bytes)) continue;
                string temp = path + "." + Guid.NewGuid().ToString("N") + ".tmp";
                try
                {
                    File.WriteAllBytes(temp, bytes);
                    if (File.Exists(path)) File.Replace(temp, path, null);
                    else File.Move(temp, path);
                }
                finally { if (File.Exists(temp)) File.Delete(temp); }
            }
            return dir;
        }
    }

    // Open the event before the mutex. A second launch during startup leaves a
    // pending signal instead of starting another browser or another engine.
    internal sealed class ReaderActivation : IDisposable
    {
        private readonly EventWaitHandle signal;
        private RegisteredWaitHandle registration;
        public ReaderActivation(string name)
        {
            signal = new EventWaitHandle(false, EventResetMode.AutoReset, name);
        }
        public void Send() { signal.Set(); }
        public void Listen(Action open)
        {
            registration = ThreadPool.RegisterWaitForSingleObject(signal,
                delegate(object state, bool timedOut) { open(); }, null, Timeout.Infinite, false);
        }
        public void Dispose()
        {
            if (registration != null) registration.Unregister(null);
            signal.Dispose();
        }
    }

    internal sealed class DesktopReaderHost : Form
    {
        private readonly WebView2 view;
        private readonly Uri home;
        private readonly string appDir;
        private readonly Action<Exception> failed;
        private readonly ReaderOcr ocr = new ReaderOcr();
        private long documentId;
        private static bool loaderReady;
        private bool allowClose, initialized;
        private string request;
        private TaskCompletionSource<bool> ack;
        private Task<bool> closing;
        public event EventHandler SaveNotConfirmed;

        public static bool IsReaderUrl(string url)
        {
            Uri address;
            return Uri.TryCreate(url, UriKind.Absolute, out address)
                && address.Scheme == Uri.UriSchemeHttp && address.Host == "127.0.0.1"
                && address.UserInfo.Length == 0 && address.AbsolutePath == "/"
                && address.Query.Length == 0 && address.Fragment.Length == 0;
        }

        internal bool SameOrigin(string url)
        {
            Uri address;
            return Uri.TryCreate(url, UriKind.Absolute, out address)
                && address.UserInfo.Length == 0 && address.Scheme == home.Scheme
                && address.Host == home.Host && address.Port == home.Port;
        }

        public DesktopReaderHost(string url, string appDir, Icon icon, Action<Exception> failed)
        {
            if (!IsReaderUrl(url)) throw new ArgumentException("Expected the local reader origin.");
            this.home = new Uri(url);
            this.appDir = appDir;
            this.failed = failed;
            Text = "TachiMeowmi";
            Icon = icon;
            BackColor = Color.FromArgb(17, 19, 24);
            StartPosition = FormStartPosition.CenterScreen;
            MinimumSize = new Size(480, 360);
            Rectangle area = Screen.FromPoint(Cursor.Position).WorkingArea;
            Size = new Size(Math.Min(1440, area.Width), Math.Min(960, area.Height));
            view = new WebView2 { Dock = DockStyle.Fill, DefaultBackgroundColor = BackColor };
            Controls.Add(view);
            Shown += delegate { InitializeReader(); };
        }

        public void Reveal()
        {
            if (IsDisposed || closing != null) return;
            if (!Visible) Show();
            if (WindowState == FormWindowState.Minimized) WindowState = FormWindowState.Normal;
            Activate();
            view.Focus();
        }

        private async void InitializeReader()
        {
            try
            {
                if (!loaderReady)
                {
                    CoreWebView2Environment.SetLoaderDllFolderPath(DesktopDependencies.PrepareLoader(appDir));
                    loaderReady = true;
                }
                string profile = Path.Combine(appDir, "webview2-profile");
                CoreWebView2Environment env = await CoreWebView2Environment.CreateAsync(null, profile, null);
                if (IsDisposed || closing != null) return;
                await view.EnsureCoreWebView2Async(env);
                if (IsDisposed || closing != null) return;
                CoreWebView2 core = view.CoreWebView2;
                core.Settings.AreHostObjectsAllowed = false;
                core.Settings.IsWebMessageEnabled = true;
                core.NavigationStarting += delegate(object sender, CoreWebView2NavigationStartingEventArgs args)
                {
                    if (SameOrigin(args.Uri))
                    {
                        documentId++;
                        return;
                    }
                    args.Cancel = true;
                    if (args.IsUserInitiated && !args.IsRedirected) OpenWebLink(args.Uri);
                };
                core.NewWindowRequested += delegate(object sender, CoreWebView2NewWindowRequestedEventArgs args)
                {
                    args.Handled = true;
                    if (!args.IsUserInitiated) return;
                    if (SameOrigin(args.Uri)) core.Navigate(args.Uri);
                    else OpenWebLink(args.Uri);
                };
                core.WebMessageReceived += OnMessage;
                bool loaded = false;
                core.NavigationCompleted += delegate(object sender, CoreWebView2NavigationCompletedEventArgs args)
                {
                    if (args.IsSuccess) loaded = true;
                    else if (!loaded && args.WebErrorStatus != CoreWebView2WebErrorStatus.OperationCanceled)
                        ReportFailure(new InvalidOperationException("The local reader did not load."));
                };
                core.ProcessFailed += delegate(object sender, CoreWebView2ProcessFailedEventArgs args)
                {
                    if (args.ProcessFailedKind == CoreWebView2ProcessFailedKind.BrowserProcessExited ||
                        args.ProcessFailedKind == CoreWebView2ProcessFailedKind.RenderProcessExited)
                        ReportFailure(new InvalidOperationException("The embedded reader stopped."));
                };
#if DESKTOP_TEST
                if (ConfigureFixture != null) ConfigureFixture(core);
#endif
                initialized = true;
                core.Navigate(home.AbsoluteUri);
            }
            catch (Exception ex) { ReportFailure(ex); }
        }

#if DESKTOP_TEST
        internal Action<CoreWebView2> ConfigureFixture;
        protected override bool ShowWithoutActivation { get { return true; } }
#endif
        private void ReportFailure(Exception error)
        {
            if (IsDisposed || closing != null || !IsHandleCreated) return;
            BeginInvoke((Action)delegate
            {
                if (IsDisposed || closing != null) return;
                Dispose();
                failed(error);
            });
        }

        private static void OpenWebLink(string url)
        {
            Uri link;
            if (!Uri.TryCreate(url, UriKind.Absolute, out link) ||
                (link.Scheme != Uri.UriSchemeHttp && link.Scheme != Uri.UriSchemeHttps)) return;
            try { Process.Start(new ProcessStartInfo(link.AbsoluteUri) { UseShellExecute = true }); }
            catch { /* Keep the reader open if Windows has no associated browser. */ }
        }

        private async void OnMessage(object sender, CoreWebView2WebMessageReceivedEventArgs args)
        {
            if (!SameOrigin(args.Source)) return;
            string message;
            try { message = args.TryGetWebMessageAsString(); }
            catch (ArgumentException) { return; }
            if (ack != null && message == "saved:" + request) ack.TrySetResult(true);
            else if (ack != null && message == "failed:" + request) ack.TrySetResult(false);
            else if (closing == null && message != null && message.StartsWith("ocr:", StringComparison.Ordinal))
            {
                long sourceDocument = documentId;
                try
                {
                    string reply = await ocr.ReplyAsync(message);
                    if (reply != null && !IsDisposed && closing == null && sourceDocument == documentId &&
                        SameOrigin(view.CoreWebView2.Source))
                        view.CoreWebView2.PostWebMessageAsString(reply);
                }
                catch (Exception) { /* A closed or failed WebView cannot accept the reply. */ }
            }
        }

        protected override void OnFormClosing(FormClosingEventArgs e)
        {
            if (!allowClose && e.CloseReason == CloseReason.UserClosing)
            {
                e.Cancel = true;
                RequestCloseAsync();
            }
            base.OnFormClosing(e);
        }

        public Task<bool> RequestCloseAsync()
        {
            if (closing == null) closing = FinishCloseAsync();
            return closing;
        }

        private async Task<bool> FinishCloseAsync()
        {
            // Never re-enter FormClosing or destroy a control inside its COM callback.
            await Task.Yield();
            bool saved = !initialized;
            try
            {
                if (initialized && !IsDisposed)
                {
                    view.Enabled = false;
                    request = Guid.NewGuid().ToString("N");
                    ack = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
                    view.CoreWebView2.PostWebMessageAsString("flush:" + request);
                    Task winner = await Task.WhenAny(ack.Task, Task.Delay(1800));
                    saved = winner == ack.Task && ack.Task.Result;
                }
            }
            catch { saved = false; }
            finally
            {
                ack = null;
                allowClose = true;
                if (!IsDisposed) Close();
            }
            if (!saved && SaveNotConfirmed != null) SaveNotConfirmed(this, EventArgs.Empty);
            return saved;
        }
    }
}
