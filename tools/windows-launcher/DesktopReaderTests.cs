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
                Directory.CreateDirectory(root);
                var fixtureVault = new VaultService(Path.Combine(root, "fixture-vault.json"), root,
                    Path.Combine(root, "fixture-config.json"));
                string hidden = BridgeHelper.GetVaultHiddenCategoriesPath(root);
                Check((bool)fixtureVault.GetStatus()["visibilityVerified"], "new Vault has no hidden list yet");
                foreach (string invalid in new[] { "", "{}", "{", "{\"hiddenCategoryNames\":[],\"hiddenMangaKeys\":[null]}" })
                {
                    File.WriteAllText(hidden, invalid);
                    Check(!(bool)fixtureVault.GetStatus()["visibilityVerified"], "reject damaged Vault visibility");
                }
                File.WriteAllText(hidden, "{\"hiddenCategoryNames\":[\"Private\"],\"hiddenMangaKeys\":[]}");
                Check((bool)fixtureVault.GetStatus()["visibilityVerified"] &&
                    fixtureVault.ShouldSkipMangaForBackup("12|/hidden", new[] { "Private" }), "Vault recovery");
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

        private const string Fixture = @"<!doctype html><link rel='stylesheet' href='/styles.css'>
        <link rel='stylesheet' href='/discover.css'><link rel='stylesheet' href='/activity.css'>
        <link rel='stylesheet' href='/notebook.css'><link rel='stylesheet' href='/vision.css'>
        <div id='modal-root' class='modal-root'></div><div id='toast-root' class='toast-root'></div>
        <div id='stage' style='padding:24px'></div><script type='module'>
            import {api, vaultBridge, bookmarksBridge} from '/js/graphql.js';
            import {store} from '/js/state.js';
            import {renderReaderView} from '/js/views/reader.js';
            import {renderHomeView} from '/js/views/home.js';
            import {renderMoreView} from '/js/views/more.js';
            import {renderDiscover} from '/js/discover.js';
            import {recognizePage} from '/js/text-lens.js';
            import {localDay} from '/js/reading-activity.js';
            const send = s => window.chrome.webview.postMessage(s);
            const checkpoint = async name => {
                await new Promise(resolve => requestAnimationFrame(resolve));
                await new Promise(resolve => {
                    const done = e => {
                        if (e.data !== 'checked:' + name) return;
                        window.chrome.webview.removeEventListener('message', done);
                        resolve();
                    };
                    window.chrome.webview.addEventListener('message', done);
                    send('check:' + name);
                });
            };
            try {
                window.fetch = () => { throw Error('no live calls'); };
                store.getReaderPrefs = () => ({mode:'paged-ltr'});
                store.getAppSettings = () => ({incognitoMode:false,preferredLanguage:'en',contentFilterMode:'safe'});
                const el = selector => {
                    const item = document.querySelector(selector);
                    if (!item) throw Error('Missing ' + selector);
                    return item;
                };
                const expect = (ok, message) => { if (!ok) throw Error(message); };
                const waitFor = async (check, label) => {
                    const start = performance.now();
                    while (!check()) {
                        if (performance.now() - start > 6000) throw Error('Timed out: ' + label);
                        await new Promise(resolve => setTimeout(resolve, 25));
                    }
                };
                const today = localDay(new Date());
                const activity = [{key:'tachimeowmi.activityV1',value:JSON.stringify([[today,'a'.repeat(32),900000,2]])}];
                api.getLibrary = async () => [
                    {id:1,title:'Birch',url:'/birch',unreadCount:12,genre:['Mystery'],meta:activity},
                    {id:2,title:'Maple',url:'/maple',unreadCount:1,genre:['Mystery']},
                    {id:3,title:'Hidden',url:'/hidden',unreadCount:22,genre:['Mystery'],categories:{nodes:[{id:4,name:'Private'}]}}
                ].map(m => ({sourceId:'12',inLibrary:true,categories:{nodes:[]},...m}));
                api.getCategories = async () => [{id:4,name:'Private'}];
                const vault = {enabled:true,isUnlocked:false,hiddenCategoryNames:['Private'],hiddenMangaKeys:[]};
                vaultBridge.getStatus = async () => ({ok:true,vault});
                let destination = null;
                store.navigate = target => { destination = target; };
                const closeHome = await renderHomeView(el('#stage'));
                expect(document.querySelectorAll('.manga-card').length === 2, 'Vault visibility');
                el('#smart-shelf-toggle').click();
                el('#smart-shelf-auto').click();
                el('#smart-shelf-name').value = 'Weekend';
                el('#smart-shelf-query').value = 'genre:mystery unread:>=10';
                await checkpoint('shelves');
                el('#smart-shelf-form').requestSubmit();
                expect(el('#smart-shelf-row').textContent.includes('Weekend'), 'saved smart shelf');
                expect(document.querySelectorAll('.manga-card').length === 1, 'saved rule filtering');
                el('#smart-shelf-random').click();
                expect(destination === '#manga/1', 'filtered random');
                closeHome();
                const stageRoot = el('#stage');
                const closeStats = await renderMoreView(stageRoot,{section:'stats'});
                await waitFor(() => document.querySelector('.activity-calendar time.active'), 'calendar load');
                expect(document.querySelectorAll('.activity-calendar time.active').length === 1, 'calendar readings');
                const goal = el('#activity-goal').textContent;
                el('[data-activity=increase]').click();
                expect(el('#activity-goal').textContent !== goal, 'daily goal');
                el('[data-activity=prev]').click();
                expect(!document.querySelector('.activity-calendar time.active'), 'calendar prior month');
                el('[data-activity=next]').click();
                await checkpoint('activity');
                closeStats();
                bookmarksBridge.list = async () => ({ok:true,bookmarks:[
                    {id:'one',mangaKey:'12|/birch',mangaId:1,mangaTitle:'Birch',chapterId:5,chapterName:'Opening',pageIndex:2},
                    {id:'secret',mangaKey:'12|/hidden',mangaId:3,mangaTitle:'Hidden',chapterId:9,pageIndex:2}
                ]});
                const closeBookmarks = await renderMoreView(stageRoot,{section:'bookmarks'});
                await waitFor(() => document.querySelector('[data-organize]'), 'bookmark load');
                expect(document.querySelectorAll('[data-organize]').length === 1, 'private bookmarks excluded');
                el('[data-organize]').click();
                el('#collection-name').value = 'Favorites';
                el('#collection-form').requestSubmit();
                await waitFor(() => stageRoot.textContent.includes('Favorites'), 'bookmark assignment');
                await checkpoint('collection');
                closeBookmarks();
                const controller = new AbortController();
                const source = {id:'12',name:'Test',displayName:'Test',lang:'en',supportsLatest:true,
                    contentWarning:'SAFE',extension:{isInstalled:true,isObsolete:false,contentWarning:'SAFE'}};
                const blockLiveFetch = window.fetch;
                window.fetch = async (url, opts) => {
                    if (url !== '/api/graphql') throw Error('Test refuses external discovery');
                    const q = JSON.parse(opts.body).query;
                    const data = q.includes('DiscoverSources') ? {sources:{nodes:[source]}} : {fetchSourceManga:{mangas:[
                        {id:5,sourceId:'12',title:'Cypress',url:'/cypress',genre:['Mystery'],inLibrary:false},
                        ...(await api.getLibrary())
                    ]}};
                    return new Response(JSON.stringify({data}),{status:200,headers:{'Content-Type':'application/json'}});
                };
                await renderDiscover(stageRoot,{library:await api.getLibrary(),vaultState:vault,
                    renderCard:m => '<span>' + store.escapeHtml(m.title) + '</span>',signal:controller.signal});
                expect(stageRoot.textContent.includes('Cypress') && !stageRoot.textContent.includes('Hidden'), 'new titles only');
                const discover = id => [...document.querySelectorAll('[data-discover]')].find(b => b.dataset.discover === id);
                discover('mode:SAVED').click();
                discover('new').click();
                el('#discover-pane [name=label]').value = 'Weekends';
                el('#discover-pane [name=query]').value = 'Mystery';
                el('#discover-pane form').requestSubmit();
                await waitFor(() => stageRoot.textContent.includes('Weekends'), 'saved search');
                await checkpoint('discover');
                controller.abort();
                window.fetch = blockLiveFetch;
                const sample = document.createElement('canvas');
                sample.width=560; sample.height=125;
                const context=sample.getContext('2d');
                context.fillStyle='white'; context.fillRect(0,0,560,125);
                context.fillStyle='black'; context.font='bold 64px Arial'; context.fillText('HELLO WORLD',16,83);
                const text = await recognizePage(sample,'en');
                expect(/HELLO\s+WORLD/i.test(text), 'native English recognition');
                send('verified:discover,calendar,collections,ocr');
                el('#stage').removeAttribute('style');
                el('#stage').className = 'reader-root';
                store.getReaderPrefs = () => ({mode:'webtoon',fit:'width',autoScrollSpeed:1});
                const anchor = JSON.stringify({chapterUrl:'/ch/5', page:0, pageCount:2,
                    offsetPpm:600000, updatedAt:123456});
                api.getManga = async () => ({id:1,title:'Birch',sourceId:'12',url:'/birch',categories:{nodes:[]},
                    meta:[{key:'tachimeowmi.readingAnchor',value:anchor}],
                    chapters:[{id:5,url:'/ch/5',name:'Tall',isDownloaded:true,lastPageRead:0}]});
                const strip = '/strip.svg';
                api.fetchChapterPages = async () => ({pages:[strip,strip]});
                let captured = null;
                api.updateChapter = async () => {};
                api.setReadingAnchor = async (id, raw) => { captured = JSON.parse(raw); };
                const closeStrip = await renderReaderView(el('#stage'), {mangaId:1,chapterId:5});
                const stage = el('#reader-stage');
                const img = el('#reader-stage img');
                await img.decode();
                await checkpoint('resume');
                const height = img.getBoundingClientRect().height;
                expect(height > 2 * stage.clientHeight && Math.abs(stage.scrollTop / height - 0.6) < 0.005,
                    'fractional restore: ' + stage.scrollTop + '/' + height);
                el('#reader-controls-btn').click();
                const timers = document.querySelectorAll('[data-sleep-minutes]');
                expect(timers.length === 4, 'timer choices');
                timers[1].click();
                expect(timers[1].getAttribute('aria-pressed') === 'true', 'timer selection');
                await checkpoint('timer');
                el('#reader-adaptive').click();
                expect(el('#reader-adaptive').checked, 'adaptive reading enabled');
                el('#reader-note').click();
                await waitFor(() => document.querySelector('#chapter-note-text'), 'chapter note');
                el('#chapter-note-text').value = 'Check this detail later';
                el('#chapter-note-form').requestSubmit();
                await waitFor(() => !document.querySelector('#chapter-note-form'), 'save chapter note');
                el('#reader-controls-btn').click();
                el('#reader-note').click();
                await waitFor(() => document.querySelector('#chapter-note-text'), 'reopen note');
                expect(el('#chapter-note-text').value === 'Check this detail later', 'saved chapter note');
                el('#chapter-note-cancel').click();
                stage.dispatchEvent(new Event('pointerdown'));
                stage.scrollTop = Math.floor(height * 0.35);
                stage.dispatchEvent(new Event('scroll'));
                window.dispatchEvent(new Event('pagehide'));
                await checkpoint('saved');
                expect(captured && captured.chapterUrl === '/ch/5' && captured.page === 0 &&
                    Math.abs(captured.offsetPpm - 350000) < 5000, 'fractional save');
                closeStrip();
                store.getReaderPrefs = () => ({mode:'paged-ltr'});
                api.getManga = async () => ({title:'Fixture',chapters:[{id:7,name:'Demo',isDownloaded:true}]});
                api.fetchChapterPages = async () => ({pages:Array(10).fill('/page.svg')});
                api.updateChapter = async (id, patch) => {
                    await new Promise(resolve => setTimeout(resolve, 60));
                    send('write:' + id + ':' + patch.lastPageRead + ':' + !!patch.isRead);
                };
                await renderReaderView(document.querySelector('#stage'), {mangaId:1,chapterId:7});
                const s = document.querySelector('#reader-scrubber');
                await el('#reader-stage img').decode();
                el('#reader-controls-btn').click();
                el('#reader-guided').click();
                await waitFor(() => document.querySelector('.vision-view [data-counter]')?.textContent.includes('Panel 1 / 3'),
                    'three panels with grey gutters');
                await checkpoint('guided');
                el('.vision-view [data-next]').click();
                expect(el('.vision-view [data-counter]').textContent.includes('Panel 2 / 3'), 'next detected panel');
                el('.vision-view [data-prev]').click();
                expect(el('.vision-view [data-counter]').textContent.includes('Panel 1 / 3'), 'previous detected panel');
                el('.vision-view [data-close]').click();
                await waitFor(() => !document.querySelector('.vision-view[open]'), 'guided dismissal');
                el('#reader-page-counter').click();
                expect(document.querySelectorAll('[data-preview-page]').length === 10, 'page preview count');
                await checkpoint('pages');
                document.querySelectorAll('[data-preview-page]')[3].click();
                expect(s.value === '4' && !el('#reader-tools-return').hidden, 'preview jump');
                el('#reader-tools-return').click();
                expect(s.value === '1' && el('#reader-tools-return').hidden, 'return to original page');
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
                        else if (path == "/styles.css" || path == "/discover.css" || path == "/activity.css" ||
                            path == "/notebook.css" || path == "/vision.css")
                        {
                            type = "text/css";
                            body = Asset(path.Substring(1));
                        }
                        else if (path == "/strip.svg" || path == "/page.svg")
                        {
                            type = "image/svg+xml";
                            body = "<svg xmlns='http://www.w3.org/2000/svg' width='400' height='" +
                                (path == "/strip.svg" ? "4000" : "600") + "'>" +
                                "<rect width='400' height='4000' fill='#ccc'/>" +
                                "<path d='M10 10h380v230H10z M10 250h180v340H10z M200 250h190v340H200z' fill='#505050'/></svg>";
                        }
                        else if (path.StartsWith("/js/", StringComparison.Ordinal) &&
                            path.EndsWith(".js", StringComparison.Ordinal) && !path.Contains(".."))
                        {
                            type = "text/javascript";
                            body = Asset(path.Substring(1));
                        }
                        args.Response = core.Environment.CreateWebResourceResponse(
                            new MemoryStream(Encoding.UTF8.GetBytes(body)), 200, "OK",
                            "Content-Type: " + type + "; charset=utf-8\r\nCache-Control: no-store");
                    };
                    core.WebMessageReceived += async delegate(object sender, CoreWebView2WebMessageReceivedEventArgs args)
                    {
                        string message = args.TryGetWebMessageAsString();
                        if (message == "check:shelves" || message == "check:timer" || message == "check:pages" ||
                            message == "check:resume" || message == "check:saved" || message == "check:activity" ||
                            message == "check:collection" || message == "check:discover" || message == "check:guided")
                        {
                            try
                            {
                                string name = message.Substring(6);
                                if (name != "resume" && name != "saved" &&
                                    Environment.GetEnvironmentVariable("TACHI_FIXTURE_PREVIEWS") == "1")
                                {
                                    using (Stream output = File.Create(Path.Combine(root, name + ".png")))
                                        await core.CapturePreviewAsync(CoreWebView2CapturePreviewImageFormat.Png, output);
                                }
                                core.PostWebMessageAsString("checked:" + name);
                            }
                            catch (Exception ex) { ready.TrySetException(ex); }
                        }
                        if (message == "verified:discover,calendar,collections,ocr")
                            Console.WriteLine("PASS Discover, calendar, collections, native English OCR");
                        if (message == "ready") ready.TrySetResult(true);
                        if (message == "write:7:5:false") writes++;
                        if (message.StartsWith("error:")) ready.TrySetException(new Exception(message));
                    };
                };
                Check(form.SameOrigin(origin + "#home") && !form.SameOrigin("http://127.0.0.1:47984/"),
                    "reject wrong-origin replies");
                form.Show();
                if (await Task.WhenAny(ready.Task, Task.Delay(90000)) != ready.Task)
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
