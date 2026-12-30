using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Net;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Web.Script.Serialization;

// Offline checks for the MangaDex Follows part of TachiMeowmiLauncher.cs. Made-up IDs, names and
// tokens only: no real account and no network. Run with test-mangadex-relay.ps1, which copies the
// marked part of the launcher source in place of the __REGION__ line below and compiles the result.
// It does not start the launcher, and it reads and writes nothing outside a temporary folder.
namespace TachiMeowmiLauncher
{
//__REGION__

    class Call
    {
        public string Method;
        public string Url;
        public string Bearer;
        public string Form;
    }

    class FakeMangaDex
    {
        public readonly List<Call> Calls = new List<Call>();
        public readonly Queue<MangaDexHttpResult> Scripted = new Queue<MangaDexHttpResult>();
        public Func<Call, MangaDexHttpResult> Handler;
        public bool Throw;

        public MangaDexHttpResult Execute(string method, string url, string bearer, string form)
        {
            Call call = new Call();
            call.Method = method;
            call.Url = url;
            call.Bearer = bearer;
            call.Form = form;
            Calls.Add(call);
            if (Throw) throw new WebException("SECRET-LEAK-CANARY connection refused");
            if (Scripted.Count > 0) return Scripted.Dequeue();
            return Handler(call);
        }
    }

    static class Harness
    {
        const string IdA = "11111111-1111-4111-8111-111111111111";
        const string IdB = "22222222-2222-4222-8222-222222222222";
        const string IdC = "33333333-3333-4333-8333-333333333333";
        const string FakeSecret = "fake-client-secret-0001";
        const string FakeRefresh = "fake-refresh-token-0001";
        const string FakePassword = "fake-password-0001";

        static int failures = 0;
        static int checks = 0;
        static readonly JavaScriptSerializer Json = new JavaScriptSerializer();

        static void Check(bool condition, string what)
        {
            checks++;
            if (!condition)
            {
                failures++;
                Console.WriteLine("FAIL: " + what);
            }
        }

        /// <summary>A failure may carry a short code, two numbers, and optional sanitized detail/step.</summary>
        static void CheckFailureShape(Dictionary<string, object> result, string what)
        {
            foreach (string key in result.Keys)
            {
                Check(key == "ok" || key == "code" || key == "upstreamStatus" || key == "retryAt" ||
                      key == "upstreamDetail" || key == "upstreamStep", what + ": unexpected field " + key);
            }
            Check(Regex.IsMatch(S(result, "code"), "^[A-Z_]{3,24}$"), what + ": code is a short fixed word");
            if (result.ContainsKey("upstreamStep"))
            {
                string step = S(result, "upstreamStep");
                Check(step == "follows" || step == "statuses" || step == "details", what + ": invalid upstreamStep " + step);
            }
            if (result.ContainsKey("upstreamDetail"))
            {
                string detail = S(result, "upstreamDetail");
                Check(detail.Length > 0 && detail.Length <= 160, what + ": upstreamDetail length out of bounds");
                Check(detail.IndexOf("http://", StringComparison.OrdinalIgnoreCase) < 0 &&
                      detail.IndexOf("https://", StringComparison.OrdinalIgnoreCase) < 0, what + ": upstreamDetail leaked URL");
                Check(detail.IndexOf("Bearer ", StringComparison.OrdinalIgnoreCase) < 0, what + ": upstreamDetail leaked Bearer");
            }
        }

        static MangaDexHttpResult Reply(int status, string body)
        {
            MangaDexHttpResult r = new MangaDexHttpResult();
            r.Status = status;
            r.Body = body;
            return r;
        }

        static string TokenReply(string access, string refresh)
        {
            return "{\"access_token\":\"" + access + "\",\"refresh_token\":\"" + refresh + "\",\"expires_in\":900}";
        }

        static string Title(string id, string name, string cover)
        {
            return "{\"id\":\"" + id + "\",\"type\":\"manga\",\"attributes\":{\"title\":{\"en\":\"" + name + "\"}," +
                   "\"contentRating\":\"safe\",\"availableTranslatedLanguages\":[\"en\",\"fr\"]}," +
                   "\"relationships\":[{\"type\":\"author\",\"id\":\"x\"},{\"type\":\"cover_art\",\"attributes\":{\"fileName\":\"" + cover + "\"}}]}";
        }

        static string FakeId(int n)
        {
            return n.ToString("D8", CultureInfo.InvariantCulture) + "-0000-4000-8000-000000000000";
        }

        static string NewStore(string dir)
        {
            return Path.Combine(dir, "store-" + Guid.NewGuid().ToString("N") + ".dat");
        }

        static string S(Dictionary<string, object> d, string key)
        {
            object v;
            return d.TryGetValue(key, out v) && v != null ? Convert.ToString(v, CultureInfo.InvariantCulture) : "";
        }

        static MangaDexService SignedIn(FakeMangaDex fake, string store)
        {
            MangaDexService service = new MangaDexService(store, fake.Execute, 0);
            fake.Scripted.Enqueue(Reply(200, TokenReply("access-1", FakeRefresh)));
            Dictionary<string, object> result = service.SignIn("someone", FakePassword, "personal-client-abc", FakeSecret);
            Check(S(result, "ok") == "True", "sign-in helper should succeed");
            return service;
        }

        static int Main()
        {
            string dir = Path.Combine(Path.GetTempPath(), "acct003-md-harness-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(dir);
            try
            {
                Rules();
                Protection();
                SignInSavesOnlyWhatIsNeeded(dir);
                SignInRefusals(dir);
                LibraryPagingAndDetails(dir);
                ExpiredTokenIsRefreshedOnce(dir);
                RejectedTwiceEndsTheSession(dir);
                RateLimitIsNeverRetried(dir);
                NetworkFailureLeaksNothing(dir);
                EmptyAccount(dir);
                SignOutForgetsEverything(dir);
                DamagedStoreIsSignedOut(dir);
                FollowsLimitClampedAtCollectionWindow(dir);
                UpstreamDetailSanitizationAndStep(dir);
                FetchDetailsSplitsAndSkipsBadBatches(dir);
                ParseListIdCases();
                PublicListUnauthenticated(dir);
                PublicDetailsUnauthenticatedDedupCapAndSplit(dir);
                SimilarWorksDirectIdAndSearchMatch();
                SimilarWorksHtmlAndSynopsisCap();
                SimilarWorksFiltersAdultAndNonManga();
                SimilarWorksTagFiltering();
                SimilarWorksDedupSeedExclusionAndCap();
                SimilarWorksRelationLabels();
                SimilarWorksCacheAndErrors();
            }
            catch (Exception ex)
            {
                failures++;
                Console.WriteLine("FAIL: harness threw " + ex.GetType().Name + ": " + ex.Message);
            }
            finally
            {
                try { Directory.Delete(dir, true); } catch { }
            }
            Console.WriteLine("checks=" + checks + " failures=" + failures);
            return failures == 0 ? 0 : 1;
        }

        static void Rules()
        {
            Check(MangaDexService.NormalizeId(IdA.ToUpperInvariant()) == IdA, "id is lower-cased");
            foreach (string bad in new string[] { "", null, "abc", IdA + "/../x", IdA + "?x=1", " " + IdA, "/manga/" + IdA })
            {
                Check(MangaDexService.NormalizeId(bad) == null, "bad id refused: " + bad);
            }
            Check(MangaDexService.ShouldSendAuth("https://api.mangadex.org/manga/status"), "api host allowed");
            Check(MangaDexService.ShouldSendAuth(MangaDexService.TokenUrl), "auth host allowed");
            foreach (string bad in new string[]
            {
                "http://api.mangadex.org/manga/status",
                "https://uploads.mangadex.org/covers/x/y.jpg",
                "https://mangadex.org/",
                "https://api.mangadex.org.evil.example/",
                "https://evil.example/?u=https://api.mangadex.org/",
                "https://api.mangadex.org@evil.example/",
                "https://user:pw@api.mangadex.org/",
                "https://api.mangadex.org:8443/",
                "https://api.mangadex.org\\@evil.example/",
                "//api.mangadex.org/",
                "",
                null,
            })
            {
                Check(!MangaDexService.ShouldSendAuth(bad), "token must not go to: " + bad);
            }
        }

        static void Protection()
        {
            byte[] plain = Encoding.UTF8.GetBytes("made-up value " + FakeSecret);
            byte[] sealedBytes = MangaDexProtection.Protect(plain);
            Check(Encoding.UTF8.GetString(sealedBytes).IndexOf(FakeSecret, StringComparison.Ordinal) < 0, "sealed bytes do not contain the value");
            Check(Encoding.UTF8.GetString(MangaDexProtection.Unprotect(sealedBytes)) == "made-up value " + FakeSecret, "protect then open returns the value");
            sealedBytes[sealedBytes.Length / 2] ^= 0x5A;
            bool refused = false;
            try { MangaDexProtection.Unprotect(sealedBytes); } catch (Exception) { refused = true; }
            Check(refused, "tampered sealed bytes are refused");
        }

        static void SignInSavesOnlyWhatIsNeeded(string dir)
        {
            FakeMangaDex fake = new FakeMangaDex();
            string store = NewStore(dir);
            MangaDexService service = new MangaDexService(store, fake.Execute, 0);
            Check(S(service.GetStatus(), "signedIn") == "False" && S(service.GetStatus(), "clientSaved") == "False", "starts signed out");

            fake.Scripted.Enqueue(Reply(200, TokenReply("access-1", FakeRefresh)));
            Dictionary<string, object> result = service.SignIn("  someone  ", FakePassword, " personal-client-abc ", " " + FakeSecret + " ");
            Check(S(result, "ok") == "True" && S(result, "signedIn") == "True", "sign-in succeeds");
            Check(fake.Calls.Count == 1, "sign-in is one request");
            Call call = fake.Calls[0];
            Check(call.Method == "POST" && call.Url == MangaDexService.TokenUrl && call.Bearer == null, "sign-in posts to the token address without a bearer");
            Check(call.Form == "grant_type=password&username=someone&password=" + FakePassword + "&client_id=personal-client-abc&client_secret=" + FakeSecret, "sign-in form is exact: " + call.Form);

            string onDisk = File.ReadAllText(store);
            Check(onDisk.StartsWith("v1:", StringComparison.Ordinal), "store has the version prefix");
            foreach (string secret in new string[] { FakeSecret, FakeRefresh, FakePassword, "someone", "personal-client-abc", "access-1" })
            {
                Check(onDisk.IndexOf(secret, StringComparison.Ordinal) < 0, "store file does not show: " + secret);
                string raw = Encoding.UTF8.GetString(Convert.FromBase64String(onDisk.Substring(3)));
                Check(raw.IndexOf(secret, StringComparison.Ordinal) < 0, "decoded store bytes do not show: " + secret);
            }
            string opened = Encoding.UTF8.GetString(MangaDexProtection.Unprotect(Convert.FromBase64String(onDisk.Substring(3))));
            Check(opened.IndexOf(FakeRefresh, StringComparison.Ordinal) >= 0 && opened.IndexOf(FakeSecret, StringComparison.Ordinal) >= 0, "opened store holds the refresh token and client secret");
            Check(opened.IndexOf(FakePassword, StringComparison.Ordinal) < 0 && opened.IndexOf("someone", StringComparison.Ordinal) < 0, "password and username are never saved");
            Check(!File.Exists(store + ".tmp"), "no temporary store file is left behind");
            Check(Json.Serialize(result).IndexOf(FakeRefresh, StringComparison.Ordinal) < 0 && Json.Serialize(result).IndexOf("access-1", StringComparison.Ordinal) < 0, "sign-in result carries no token");

            // A new launcher start: no token in memory, so the saved refresh token is used.
            MangaDexService restarted = new MangaDexService(store, fake.Execute, 0);
            Check(S(restarted.GetStatus(), "signedIn") == "True", "still signed in after a restart");
        }

        static void SignInRefusals(string dir)
        {
            FakeMangaDex fake = new FakeMangaDex();
            string store = NewStore(dir);
            MangaDexService service = new MangaDexService(store, fake.Execute, 0);
            string[][] incomplete = new string[][]
            {
                new string[] { "", FakePassword, "id", FakeSecret },
                new string[] { "someone", "", "id", FakeSecret },
                new string[] { "someone", FakePassword, "", "" },
                new string[] { "someone", FakePassword, "id", "  " },
                new string[] { null, null, null, null },
            };
            foreach (string[] row in incomplete)
            {
                Check(S(service.SignIn(row[0], row[1], row[2], row[3]), "code") == MangaDexService.CodeInvalidCredentials, "incomplete details are refused");
            }
            Check(fake.Calls.Count == 0, "incomplete details send nothing");

            foreach (int status in new int[] { 400, 401 })
            {
                fake.Scripted.Enqueue(Reply(status, "{\"error\":\"invalid_grant\",\"error_description\":\"SECRET-LEAK-CANARY\"}"));
                Dictionary<string, object> result = service.SignIn("someone", FakePassword, "id", FakeSecret);
                Check(S(result, "ok") == "False" && S(result, "code") == MangaDexService.CodeInvalidCredentials, "rejected sign-in (" + status + ") is invalid credentials");
                Check(Json.Serialize(result).IndexOf("CANARY", StringComparison.Ordinal) < 0, "server text is not passed on");
                CheckFailureShape(result, "rejected sign-in");
            }
            Check(!File.Exists(store), "a rejected sign-in saves nothing");

            fake.Scripted.Enqueue(Reply(200, "{\"access_token\":\"only-access\"}"));
            Check(S(service.SignIn("someone", FakePassword, "id", FakeSecret), "code") == MangaDexService.CodeBadResponse, "a reply without a refresh token is a bad response");
            fake.Scripted.Enqueue(Reply(200, "<html>not json</html>"));
            Check(S(service.SignIn("someone", FakePassword, "id", FakeSecret), "code") == MangaDexService.CodeBadResponse, "a non-JSON reply is a bad response");
            fake.Scripted.Enqueue(Reply(503, ""));
            Dictionary<string, object> down = service.SignIn("someone", FakePassword, "id", FakeSecret);
            Check(S(down, "code") == MangaDexService.CodeServerError && S(down, "upstreamStatus") == "503", "a server error is reported with its number");
            Check(!File.Exists(store), "failed sign-ins save nothing");
        }

        static void LibraryPagingAndDetails(string dir)
        {
            FakeMangaDex fake = new FakeMangaDex();
            MangaDexService service = SignedIn(fake, NewStore(dir));
            fake.Calls.Clear();

            fake.Handler = delegate(Call call)
            {
                if (call.Url.StartsWith(MangaDexService.ApiBase + "/user/follows/manga?", StringComparison.Ordinal))
                {
                    bool second = call.Url.IndexOf("offset=100", StringComparison.Ordinal) >= 0;
                    StringBuilder data = new StringBuilder();
                    int from = second ? 100 : 0;
                    // The first page is a full 100 entries, two of which are not usable titles.
                    int to = second ? 150 : 98;
                    for (int i = from; i < to; i++)
                    {
                        if (data.Length > 0) data.Append(',');
                        data.Append(i == 0 ? Title(IdA, "Alpha", "a.jpg") : Title(FakeId(i), "T" + i, "c.png"));
                    }
                    if (!second) data.Append(",{\"id\":\"not-an-id\"},42");
                    return Reply(200, "{\"result\":\"ok\",\"data\":[" + data + "],\"total\":150}");
                }
                if (call.Url == MangaDexService.ApiBase + "/manga/status")
                {
                    return Reply(200, "{\"statuses\":{\"" + IdA + "\":\"reading\",\"" + IdB.ToUpperInvariant() + "\":\"completed\",\"" + IdC + "\":\"on_hold\",\"bogus\":\"reading\",\"" + FakeId(7) + "\":7}}");
                }
                if (call.Url.StartsWith(MangaDexService.ApiBase + "/manga?", StringComparison.Ordinal))
                {
                    return Reply(200, "{\"data\":[{\"id\":\"" + IdB + "\",\"attributes\":{\"title\":{\"ja-ro\":\"Beta Romaji\"},\"contentRating\":\"erotica\"},\"relationships\":[]}]}");
                }
                return Reply(404, "{}");
            };

            Dictionary<string, object> result = service.FetchLibrary();
            Check(S(result, "ok") == "True", "library loads");
            List<object> follows = (List<object>)result["follows"];
            Check(follows.Count == 148, "148 usable follows across two pages, bad entries dropped: " + follows.Count);
            Dictionary<string, object> alpha = (Dictionary<string, object>)follows[0];
            Check(S(alpha, "id") == IdA && S(alpha, "title") == "Alpha" && S(alpha, "coverFileName") == "a.jpg" && S(alpha, "contentRating") == "safe", "first follow is parsed");
            Check(((List<object>)alpha["languages"]).Count == 2, "languages are kept");

            Dictionary<string, object> statuses = (Dictionary<string, object>)result["statuses"];
            Check(statuses.Count == 3 && S(statuses, IdB) == "completed" && !statuses.ContainsKey("bogus"), "statuses keep valid ids in lower case only");

            List<object> details = (List<object>)result["details"];
            Check(details.Count == 1, "one detail came back");
            Dictionary<string, object> beta = (Dictionary<string, object>)details[0];
            Check(S(beta, "title") == "Beta Romaji" && beta["coverFileName"] == null && S(beta, "contentRating") == "erotica", "title falls back to another language; missing cover is null");

            List<Call> followCalls = fake.Calls.FindAll(delegate(Call c) { return c.Url.IndexOf("/user/follows/manga", StringComparison.Ordinal) >= 0; });
            Check(followCalls.Count == 2, "two follow pages requested");
            Check(followCalls[0].Url == MangaDexService.ApiBase + "/user/follows/manga?limit=100&offset=0&includes%5B%5D=cover_art", "first page address is exact: " + followCalls[0].Url);
            Check(followCalls[1].Url.IndexOf("offset=100&", StringComparison.Ordinal) >= 0, "second page starts where the first ended");

            List<Call> detailCalls = fake.Calls.FindAll(delegate(Call c) { return c.Url.StartsWith(MangaDexService.ApiBase + "/manga?", StringComparison.Ordinal); });
            Check(detailCalls.Count == 1, "details asked once");
            string detailUrl = detailCalls[0].Url;
            Check(detailUrl.IndexOf("ids%5B%5D=" + IdB, StringComparison.Ordinal) >= 0 && detailUrl.IndexOf("ids%5B%5D=" + IdC, StringComparison.Ordinal) >= 0, "details ask for the status-only titles");
            Check(detailUrl.IndexOf(IdA, StringComparison.Ordinal) < 0, "details do not ask again for a followed title");
            foreach (string rating in new string[] { "safe", "suggestive", "erotica", "pornographic" })
            {
                Check(detailUrl.IndexOf("contentRating%5B%5D=" + rating, StringComparison.Ordinal) >= 0, "details ask for rating " + rating);
            }
            Check(detailUrl.IndexOf('[') < 0 && detailUrl.IndexOf(']') < 0, "square brackets are percent-encoded");

            Check(fake.Calls.Count == 4, "four requests in all, no token request: " + fake.Calls.Count);
            foreach (Call call in fake.Calls)
            {
                Check(call.Method == "GET" && call.Bearer == "access-1" && call.Form == null, "every list request is a GET with the token");
                Check(MangaDexService.ShouldSendAuth(call.Url), "every request goes to MangaDex");
            }
            string serialized = Json.Serialize(result);
            Check(serialized.IndexOf("access-1", StringComparison.Ordinal) < 0 && serialized.IndexOf(FakeRefresh, StringComparison.Ordinal) < 0, "the library result carries no token");
        }

        static void ExpiredTokenIsRefreshedOnce(string dir)
        {
            FakeMangaDex fake = new FakeMangaDex();
            string store = NewStore(dir);
            MangaDexService service = SignedIn(fake, store);
            fake.Calls.Clear();

            fake.Scripted.Enqueue(Reply(401, "{}"));
            fake.Scripted.Enqueue(Reply(200, TokenReply("access-2", "fake-refresh-token-0002")));
            fake.Handler = delegate(Call call)
            {
                if (call.Url.IndexOf("/user/follows/manga", StringComparison.Ordinal) >= 0) return Reply(200, "{\"data\":[],\"total\":0}");
                if (call.Url.EndsWith("/manga/status", StringComparison.Ordinal)) return Reply(200, "{\"statuses\":[]}");
                return Reply(404, "{}");
            };

            Dictionary<string, object> result = service.FetchLibrary();
            Check(S(result, "ok") == "True", "library loads after one refresh");
            Check(fake.Calls.Count == 4, "rejected get, refresh, retried get, statuses: " + fake.Calls.Count);
            Check(fake.Calls[1].Method == "POST" && fake.Calls[1].Url == MangaDexService.TokenUrl, "second request is the refresh");
            Check(fake.Calls[1].Form == "grant_type=refresh_token&refresh_token=" + FakeRefresh + "&client_id=personal-client-abc&client_secret=" + FakeSecret, "refresh form is exact");
            Check(fake.Calls[2].Bearer == "access-2" && fake.Calls[3].Bearer == "access-2", "the new token is used afterwards");

            // The replacement refresh token was saved: a restarted launcher uses the new one.
            FakeMangaDex later = new FakeMangaDex();
            later.Scripted.Enqueue(Reply(200, TokenReply("access-3", "fake-refresh-token-0002")));
            later.Handler = fake.Handler;
            MangaDexService restarted = new MangaDexService(store, later.Execute, 0);
            Check(S(restarted.FetchLibrary(), "ok") == "True", "restarted launcher loads");
            Check(later.Calls[0].Form.IndexOf("refresh_token=fake-refresh-token-0002&", StringComparison.Ordinal) >= 0, "restarted launcher uses the replacement refresh token");
            Check(later.Calls.Count == 3, "one refresh then two list requests: " + later.Calls.Count);
        }

        static void RejectedTwiceEndsTheSession(string dir)
        {
            FakeMangaDex fake = new FakeMangaDex();
            string store = NewStore(dir);
            MangaDexService service = SignedIn(fake, store);
            fake.Calls.Clear();

            fake.Scripted.Enqueue(Reply(401, "{}"));
            fake.Scripted.Enqueue(Reply(200, TokenReply("access-2", FakeRefresh)));
            fake.Scripted.Enqueue(Reply(401, "{}"));
            Dictionary<string, object> result = service.FetchLibrary();
            Check(S(result, "code") == MangaDexService.CodeSignInRequired, "two rejections ask for sign-in");
            Check(fake.Calls.Count == 3, "exactly one refresh and one retry: " + fake.Calls.Count);
            Dictionary<string, object> status = service.GetStatus();
            Check(S(status, "signedIn") == "False" && S(status, "clientSaved") == "True", "session ended but the client is kept");

            // Signing in again needs only the name and password.
            fake.Calls.Clear();
            fake.Scripted.Enqueue(Reply(200, TokenReply("access-9", "fake-refresh-token-0009")));
            Dictionary<string, object> again = service.SignIn("someone", FakePassword, "", "");
            Check(S(again, "ok") == "True", "sign-in with the saved client works");
            Check(fake.Calls[0].Form.EndsWith("&client_id=personal-client-abc&client_secret=" + FakeSecret, StringComparison.Ordinal), "the saved client is sent");

            // A refresh token MangaDex no longer accepts also ends the session.
            FakeMangaDex expired = new FakeMangaDex();
            expired.Scripted.Enqueue(Reply(400, "{\"error\":\"invalid_grant\"}"));
            MangaDexService restarted = new MangaDexService(store, expired.Execute, 0);
            Check(S(restarted.FetchLibrary(), "code") == MangaDexService.CodeSignInRequired, "a refused refresh token asks for sign-in");
            Check(expired.Calls.Count == 1, "a refused refresh is not repeated");
            Check(S(restarted.GetStatus(), "signedIn") == "False" && S(restarted.GetStatus(), "clientSaved") == "True", "refused refresh ends the session, keeps the client");
        }

        static void RateLimitIsNeverRetried(string dir)
        {
            FakeMangaDex fake = new FakeMangaDex();
            MangaDexService service = SignedIn(fake, NewStore(dir));
            fake.Calls.Clear();

            MangaDexHttpResult limited = Reply(429, "{}");
            limited.RetryAfter = " 1767110400 ";
            fake.Scripted.Enqueue(limited);
            Dictionary<string, object> result = service.FetchLibrary();
            Check(S(result, "code") == MangaDexService.CodeRateLimited && S(result, "retryAt") == "1767110400", "rate limit is reported with its time");
            Check(fake.Calls.Count == 1, "a rate-limited request is not repeated: " + fake.Calls.Count);
            Check(S(service.GetStatus(), "signedIn") == "True", "a rate limit does not sign the user out");

            fake.Calls.Clear();
            fake.Scripted.Enqueue(Reply(429, "{}"));
            Dictionary<string, object> noHeader = service.FetchLibrary();
            Check(S(noHeader, "code") == MangaDexService.CodeRateLimited && !noHeader.ContainsKey("retryAt"), "rate limit without a time still reports");

            fake.Calls.Clear();
            fake.Scripted.Enqueue(Reply(500, "SECRET-LEAK-CANARY"));
            Dictionary<string, object> broken = service.FetchLibrary();
            Check(S(broken, "code") == MangaDexService.CodeServerError && S(broken, "upstreamStatus") == "500", "server error is reported");
            Check(Json.Serialize(broken).IndexOf("CANARY", StringComparison.Ordinal) < 0, "server text is not passed on");
            CheckFailureShape(broken, "server error");
            CheckFailureShape(result, "rate limit");
            Check(fake.Calls.Count == 1, "a server error is not repeated");
        }

        static void NetworkFailureLeaksNothing(string dir)
        {
            FakeMangaDex fake = new FakeMangaDex();
            MangaDexService service = SignedIn(fake, NewStore(dir));
            fake.Throw = true;
            Dictionary<string, object> result = service.FetchLibrary();
            Check(S(result, "code") == MangaDexService.CodeNetwork, "a connection failure is a network problem");
            Check(Json.Serialize(result).IndexOf("CANARY", StringComparison.Ordinal) < 0, "the error text is not passed on");
            CheckFailureShape(result, "network failure");
            Dictionary<string, object> signIn = service.SignIn("someone", FakePassword, "id", FakeSecret);
            Check(S(signIn, "code") == MangaDexService.CodeNetwork, "sign-in reports the network problem too");
            Check(S(service.GetStatus(), "signedIn") == "True", "a network problem does not sign the user out");
        }

        static void EmptyAccount(string dir)
        {
            FakeMangaDex fake = new FakeMangaDex();
            MangaDexService service = SignedIn(fake, NewStore(dir));
            fake.Calls.Clear();
            fake.Handler = delegate(Call call)
            {
                if (call.Url.IndexOf("/user/follows/manga", StringComparison.Ordinal) >= 0) return Reply(200, "{\"data\":[],\"total\":0}");
                return Reply(200, "{\"statuses\":[]}");
            };
            Dictionary<string, object> result = service.FetchLibrary();
            Check(S(result, "ok") == "True" && ((List<object>)result["follows"]).Count == 0 && ((Dictionary<string, object>)result["statuses"]).Count == 0 && ((List<object>)result["details"]).Count == 0, "an empty account loads as empty");
            Check(fake.Calls.Count == 2, "an empty account takes two requests and no details request: " + fake.Calls.Count);

            MangaDexService signedOut = new MangaDexService(NewStore(dir), fake.Execute, 0);
            fake.Calls.Clear();
            Check(S(signedOut.FetchLibrary(), "code") == MangaDexService.CodeSignInRequired, "loading while signed out asks for sign-in");
            Check(fake.Calls.Count == 0, "loading while signed out sends nothing");
        }

        static void SignOutForgetsEverything(string dir)
        {
            FakeMangaDex fake = new FakeMangaDex();
            string store = NewStore(dir);
            MangaDexService service = SignedIn(fake, store);
            fake.Calls.Clear();
            Dictionary<string, object> result = service.SignOut();
            Check(S(result, "ok") == "True" && !File.Exists(store), "sign-out removes the store file");
            Check(fake.Calls.Count == 0, "sign-out sends nothing to MangaDex");
            Check(S(service.GetStatus(), "signedIn") == "False" && S(service.GetStatus(), "clientSaved") == "False", "nothing is left after sign-out");
            Check(S(service.FetchLibrary(), "code") == MangaDexService.CodeSignInRequired && fake.Calls.Count == 0, "the token in memory is gone too");
            Check(S(service.SignOut(), "ok") == "True", "signing out twice is fine");
        }

        static void DamagedStoreIsSignedOut(string dir)
        {
            FakeMangaDex fake = new FakeMangaDex();
            string store = NewStore(dir);
            SignedIn(fake, store);

            string good = File.ReadAllText(store);
            char[] chars = good.ToCharArray();
            int at = 3 + (chars.Length - 3) / 2;
            chars[at] = chars[at] == 'A' ? 'B' : 'A';
            foreach (string damaged in new string[] { new string(chars), "v1:not-base64!!", "v1:", "v2:" + good.Substring(3), "{\"refreshToken\":\"plain\"}", "" })
            {
                File.WriteAllText(store, damaged, new UTF8Encoding(false));
                MangaDexService service = new MangaDexService(store, fake.Execute, 0);
                Dictionary<string, object> status = service.GetStatus();
                Check(S(status, "ok") == "True" && S(status, "signedIn") == "False" && S(status, "clientSaved") == "False", "a damaged store reads as signed out: " + (damaged.Length > 12 ? damaged.Substring(0, 12) : damaged));
            }

            // A fresh sign-in replaces the damaged file.
            fake.Scripted.Enqueue(Reply(200, TokenReply("access-1", FakeRefresh)));
            MangaDexService fresh = new MangaDexService(store, fake.Execute, 0);
            Check(S(fresh.SignIn("someone", FakePassword, "personal-client-abc", FakeSecret), "ok") == "True", "sign-in works over a damaged store");
            Check(S(new MangaDexService(store, fake.Execute, 0).GetStatus(), "signedIn") == "True", "the replaced store is readable");
        }

        static void FollowsLimitClampedAtCollectionWindow(string dir)
        {
            FakeMangaDex fake = new FakeMangaDex();
            MangaDexService service = SignedIn(fake, NewStore(dir));
            fake.Calls.Clear();

            int nextOffset = 0;
            fake.Handler = delegate(Call call)
            {
                if (call.Url.StartsWith(MangaDexService.ApiBase + "/user/follows/manga?", StringComparison.Ordinal))
                {
                    Match mOff = Regex.Match(call.Url, @"offset=(\d+)");
                    Match mLim = Regex.Match(call.Url, @"limit=(\d+)");
                    int offset = mOff.Success ? int.Parse(mOff.Groups[1].Value, CultureInfo.InvariantCulture) : -1;
                    int limit = mLim.Success ? int.Parse(mLim.Groups[1].Value, CultureInfo.InvariantCulture) : -1;
                    Check(offset + limit <= 10000, "follows request must stay within 10000 window: offset=" + offset + " limit=" + limit);

                    if (offset == 0)
                    {
                        // Simulate jumping straight to offset 9950 by returning 9950 items total (100 then jump? No, return 9950 stub entries would be slow; use exact count check via 100 pages of 100, last page 50).
                        nextOffset = 100;
                    }
                    StringBuilder data = new StringBuilder();
                    int emit = Math.Min(limit, 100);
                    for (int i = 0; i < emit; i++)
                    {
                        if (data.Length > 0) data.Append(',');
                        data.Append(Title(FakeId(offset + i), "T" + (offset + i), "c.jpg"));
                    }
                    // Report total=12000 so paging walks all the way to offset=9950? Wait: 100 pages of 100 hits 9900->10000.
                    // Emit 70 on page 99 (offset=9800 -> 9870 -> 9970) so final page has limit=30!
                    if (offset == 9800)
                    {
                        data.Length = 0;
                        for (int i = 0; i < 70; i++)
                        {
                            if (data.Length > 0) data.Append(',');
                            data.Append(Title(FakeId(offset + i), "T" + (offset + i), "c.jpg"));
                        }
                    }
                    else if (offset == 9870)
                    {
                        data.Length = 0;
                        for (int i = 0; i < 100; i++)
                        {
                            if (data.Length > 0) data.Append(',');
                            data.Append(Title(FakeId(offset + i), "T" + (offset + i), "c.jpg"));
                        }
                    }
                    nextOffset = offset;
                    return Reply(200, "{\"result\":\"ok\",\"data\":[" + data + "],\"total\":12000}");
                }
                if (call.Url == MangaDexService.ApiBase + "/manga/status")
                {
                    return Reply(200, "{\"statuses\":[]}");
                }
                return Reply(404, "{}");
            };

            Dictionary<string, object> result = service.FetchLibrary();
            Check(S(result, "ok") == "True", "large follows collection succeeds");
            List<Call> followCalls = fake.Calls.FindAll(delegate(Call c) { return c.Url.IndexOf("/user/follows/manga", StringComparison.Ordinal) >= 0; });
            Call lastCall = followCalls[followCalls.Count - 1];
            Check(lastCall.Url.IndexOf("offset=9970", StringComparison.Ordinal) >= 0 && lastCall.Url.IndexOf("limit=30&", StringComparison.Ordinal) >= 0,
                "final follows page clamps limit to 30 at offset 9970: " + lastCall.Url);
            Check(nextOffset == 9970, "stopped cleanly at MaxCollectionWindow");
        }

        static void UpstreamDetailSanitizationAndStep(string dir)
        {
            Check(MangaDexService.ExtractUpstreamDetail("{\"errors\":[{\"detail\":\"Invalid query limit\"}]}") == "Invalid query limit",
                "extracts errors[0].detail");
            Check(MangaDexService.ExtractUpstreamDetail("{\"errors\":[{\"title\":\"Bad Request Title\"}]}") == "Bad Request Title",
                "falls back to errors[0].title");
            Check(MangaDexService.ExtractUpstreamDetail("{\"errors\":[{\"detail\":\"   \",\"title\":\"Fallback Title\"}]}") == "Fallback Title",
                "falls back to title when detail blank");
            Check(MangaDexService.ExtractUpstreamDetail("plain text error") == null, "ignores non-JSON");
            Check(MangaDexService.ExtractUpstreamDetail("{\"error_description\":\"SECRET-CANARY\"}") == null, "ignores OAuth error_description");
            Check(MangaDexService.ExtractUpstreamDetail("{\"errors\":[]}") == null, "ignores empty errors array");

            string jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTYifQ.signaturePart";
            string dirty = "Failed\r\n\t\x00with Bearer secretTok123 and " + jwt + " at https://evil.example/tok?a=1 ok";
            string sanitized = MangaDexService.ExtractUpstreamDetail("{\"errors\":[{\"detail\":\"" + dirty.Replace("\r", "\\r").Replace("\n", "\\n").Replace("\t", "\\t").Replace("\x00", "\\u0000") + "\"}]}");
            Check(sanitized != null &&
                  sanitized.IndexOf("Bearer", StringComparison.OrdinalIgnoreCase) < 0 &&
                  sanitized.IndexOf("secretTok123", StringComparison.Ordinal) < 0 &&
                  sanitized.IndexOf("eyJ", StringComparison.Ordinal) < 0 &&
                  sanitized.IndexOf("https://", StringComparison.OrdinalIgnoreCase) < 0 &&
                  sanitized.IndexOf('\n') < 0 && sanitized.IndexOf('\r') < 0 && sanitized.IndexOf('\0') < 0,
                "strips Bearer, JWT, URL, and control chars: " + sanitized);

            string tooLong = new string('x', 240);
            string capped = MangaDexService.ExtractUpstreamDetail("{\"errors\":[{\"detail\":\"" + tooLong + "\"}]}");
            Check(capped != null && capped.Length == 160, "caps upstreamDetail at 160 chars");

            Check(MangaDexService.ExtractUpstreamDetail("{\"errors\":[{\"detail\":\"Bad client_secret=abc\"}]}") == null, "drops client_secret leak");
            Check(MangaDexService.ExtractUpstreamDetail("{\"errors\":[{\"detail\":\"Bad password: xyz\"}]}") == null, "drops password leak");
            Check(MangaDexService.ExtractUpstreamDetail("{\"errors\":[{\"detail\":\"Bad refresh_token=tok\"}]}") == null, "drops refresh_token leak");

            FakeMangaDex fake = new FakeMangaDex();
            MangaDexService service = SignedIn(fake, NewStore(dir));
            fake.Calls.Clear();
            fake.Scripted.Enqueue(Reply(400, "{\"errors\":[{\"detail\":\"offset + limit cannot exceed 10000\"}]}"));
            Dictionary<string, object> followFail = service.FetchLibrary();
            CheckFailureShape(followFail, "follows 400");
            Check(S(followFail, "upstreamStatus") == "400" &&
                  S(followFail, "upstreamStep") == "follows" &&
                  S(followFail, "upstreamDetail") == "offset + limit cannot exceed 10000",
                "reports safe upstreamDetail and upstreamStep=follows");

            fake.Calls.Clear();
            fake.Scripted.Enqueue(Reply(200, "{\"data\":[],\"total\":0}"));
            fake.Scripted.Enqueue(Reply(400, "{\"errors\":[{\"title\":\"Statuses Rejected\"}]}"));
            Dictionary<string, object> statusFail = service.FetchLibrary();
            CheckFailureShape(statusFail, "statuses 400");
            Check(S(statusFail, "upstreamStep") == "statuses" && S(statusFail, "upstreamDetail") == "Statuses Rejected",
                "reports upstreamStep=statuses");
        }

        static void FetchDetailsSplitsAndSkipsBadBatches(string dir)
        {
            FakeMangaDex fake = new FakeMangaDex();
            MangaDexService service = SignedIn(fake, NewStore(dir));
            fake.Calls.Clear();

            string badId = FakeId(10); // sits in first quarter [0..24]
            StringBuilder statusMap = new StringBuilder();
            for (int i = 0; i < 100; i++)
            {
                if (statusMap.Length > 0) statusMap.Append(',');
                statusMap.Append('"').Append(FakeId(i)).Append("\":\"reading\"");
            }

            List<int> detailBatchSizes = new List<int>();
            fake.Handler = delegate(Call call)
            {
                if (call.Url.IndexOf("/user/follows/manga", StringComparison.Ordinal) >= 0)
                {
                    return Reply(200, "{\"data\":[" + Title(IdA, "Followed", "f.jpg") + "],\"total\":1}");
                }
                if (call.Url == MangaDexService.ApiBase + "/manga/status")
                {
                    return Reply(200, "{\"statuses\":{" + statusMap + "}}");
                }
                if (call.Url.StartsWith(MangaDexService.ApiBase + "/manga?", StringComparison.Ordinal))
                {
                    MatchCollection idMatches = Regex.Matches(call.Url, @"ids%5B%5D=([0-9a-f-]+)");
                    detailBatchSizes.Add(idMatches.Count);
                    if (call.Url.IndexOf("ids%5B%5D=" + badId, StringComparison.Ordinal) >= 0)
                    {
                        return Reply(400, "{\"errors\":[{\"detail\":\"Bad id in batch\"}]}");
                    }
                    StringBuilder data = new StringBuilder();
                    for (int i = 0; i < idMatches.Count; i++)
                    {
                        if (data.Length > 0) data.Append(',');
                        data.Append(Title(idMatches[i].Groups[1].Value, "Detail" + i, "d.jpg"));
                    }
                    return Reply(200, "{\"data\":[" + data + "]}");
                }
                return Reply(404, "{}");
            };

            Dictionary<string, object> result = service.FetchLibrary();
            Check(S(result, "ok") == "True", "library still succeeds when one details quarter returns 400");
            List<object> follows = (List<object>)result["follows"];
            List<object> details = (List<object>)result["details"];
            Check(follows.Count == 1, "follows preserved");
            Check(details.Count == 75, "75 healthy detail items recovered, 25 bad batch skipped: " + details.Count);
            Check(detailBatchSizes.Count == 5 &&
                  detailBatchSizes[0] == 100 &&
                  detailBatchSizes[1] == 50 &&
                  detailBatchSizes[2] == 25 &&
                  detailBatchSizes[3] == 25 &&
                  detailBatchSizes[4] == 50,
                "batch split sequence was 100 -> 50 -> 25 (skip), 25 (ok), 50 (ok)");
        }

        static void ParseListIdCases()
        {
            Check(MangaDexService.ParseListId(IdA) == IdA, "bare UUID accepted");
            Check(MangaDexService.ParseListId("  " + IdA.ToUpperInvariant() + "  ") == IdA, "trimmed uppercase bare UUID accepted");
            Check(MangaDexService.ParseListId("https://mangadex.org/list/" + IdA) == IdA, "https mangadex.org list URL accepted");
            Check(MangaDexService.ParseListId("http://mangadex.org/list/" + IdA.ToUpperInvariant()) == IdA, "http mangadex.org uppercase list URL accepted");
            Check(MangaDexService.ParseListId("https://www.mangadex.org/list/" + IdA + "/") == IdA, "www host with trailing slash accepted");
            Check(MangaDexService.ParseListId("https://mangadex.org/list/" + IdA + "/my-favorite-list") == IdA, "list URL with slug accepted");
            Check(MangaDexService.ParseListId("https://mangadex.org/list/" + IdA + "/my-slug/?tab=titles#top") == IdA, "list URL with slug, slash, query, and hash accepted");
            Check(MangaDexService.ParseListId("  https://www.mangadex.org/list/" + IdA + "?tab=feed#1  ") == IdA, "trimmed www list URL with query and hash accepted");

            string[] badInputs = new string[]
            {
                null,
                "",
                "   ",
                "not-a-uuid",
                "https://evil.example/list/" + IdA,
                "https://mangadex.org.evil.example/list/" + IdA,
                "https://api.mangadex.org/list/" + IdA,
                "https://mangadex.org/list/",
                "https://mangadex.org/list/not-a-uuid",
                "https://mangadex.org/en/list/" + IdA,
                "https://mangadex.org/title/" + IdA,
                "https://mangadex.org/list/" + IdA + "/slug/extra",
                "ftp://mangadex.org/list/" + IdA,
                "https://user:pw@mangadex.org/list/" + IdA,
                "https://mangadex.org:8443/list/" + IdA,
                "https://mangadex.org\\@evil.example/list/" + IdA,
            };
            foreach (string bad in badInputs)
            {
                Check(MangaDexService.ParseListId(bad) == null, "invalid list input refused: " + bad);
            }
        }

        static void PublicListUnauthenticated(string dir)
        {
            FakeMangaDex fake = new FakeMangaDex();
            // Even when a session is signed in, public list must NEVER attach a bearer token.
            MangaDexService service = SignedIn(fake, NewStore(dir));
            fake.Calls.Clear();

            Dictionary<string, object> invalid = service.FetchPublicList("https://evil.example/list/" + IdA);
            Check(S(invalid, "ok") == "False" && S(invalid, "code") == MangaDexService.CodeInvalidListId, "invalid list returns INVALID_LIST_ID");
            Check(fake.Calls.Count == 0, "invalid list sends no request");

            foreach (int status in new int[] { 404, 403 })
            {
                fake.Calls.Clear();
                fake.Scripted.Enqueue(Reply(status, "{\"errors\":[{\"detail\":\"SECRET-CANARY\"}]}"));
                Dictionary<string, object> missing = service.FetchPublicList("https://mangadex.org/list/" + IdA + "/private-list");
                Check(S(missing, "ok") == "False" &&
                      S(missing, "code") == MangaDexService.CodeListNotFound &&
                      S(missing, "upstreamStatus") == status.ToString(CultureInfo.InvariantCulture),
                    "list " + status + " returns LIST_NOT_FOUND with upstreamStatus");
                Check(Json.Serialize(missing).IndexOf("CANARY", StringComparison.Ordinal) < 0, "list error leaks no upstream text");
                Check(fake.Calls.Count == 1 && fake.Calls[0].Bearer == null && fake.Calls[0].Url == MangaDexService.ApiBase + "/list/" + IdA,
                    "list " + status + " sent unauthenticated GET to /list/<id>");
            }

            // Empty list returns ok with empty titles and makes only the /list call.
            fake.Calls.Clear();
            fake.Scripted.Enqueue(Reply(200, "{\"data\":{\"id\":\"" + IdA + "\",\"type\":\"custom_list\",\"attributes\":{\"name\":\"Empty List\"},\"relationships\":[{\"type\":\"user\",\"id\":\"" + IdB + "\"}]}}"));
            Dictionary<string, object> emptyList = service.FetchPublicList(IdA);
            Check(S(emptyList, "ok") == "True" && S(emptyList, "listId") == IdA && S(emptyList, "listName") == "Empty List" &&
                  ((List<object>)emptyList["titles"]).Count == 0, "empty public list succeeds");
            Check(fake.Calls.Count == 1 && fake.Calls[0].Bearer == null, "empty public list sends only unauthenticated list call");

            // Valid list deduplicates manga relationships, ignores non-manga and invalid ids, and sends bearerToken == null.
            fake.Calls.Clear();
            fake.Handler = delegate(Call call)
            {
                if (call.Url == MangaDexService.ApiBase + "/list/" + IdA)
                {
                    return Reply(200, "{\"data\":{\"id\":\"" + IdA + "\",\"type\":\"custom_list\",\"attributes\":{\"name\":\"Favorites\"}," +
                                      "\"relationships\":[{\"type\":\"user\",\"id\":\"" + IdC + "\"}," +
                                      "{\"type\":\"manga\",\"id\":\"" + IdB.ToUpperInvariant() + "\"}," +
                                      "{\"type\":\"manga\",\"id\":\"" + IdB + "\"}," +
                                      "{\"type\":\"manga\",\"id\":\"not-a-uuid\"}," +
                                      "{\"type\":\"manga\",\"id\":\"" + IdC + "\"}]}}");
                }
                if (call.Url.StartsWith(MangaDexService.ApiBase + "/manga?", StringComparison.Ordinal))
                {
                    return Reply(200, "{\"data\":[" + Title(IdB, "Beta", "b.jpg") + "," + Title(IdC, "Gamma", "g.jpg") + "]}");
                }
                return Reply(404, "{}");
            };

            Dictionary<string, object> ok = service.FetchPublicList("https://www.mangadex.org/list/" + IdA + "/favorites?tab=titles#list");
            Check(S(ok, "ok") == "True" && S(ok, "listId") == IdA && S(ok, "listName") == "Favorites", "public list returns listId and listName");
            List<object> titles = (List<object>)ok["titles"];
            Check(titles.Count == 2, "public list returns 2 deduplicated titles: " + titles.Count);
            Check(fake.Calls.Count == 2, "public list makes 2 calls (list + details)");
            foreach (Call call in fake.Calls)
            {
                Check(call.Method == "GET" && call.Bearer == null && call.Form == null, "public list request must have null bearerToken: " + call.Url);
            }
            string detailUrl = fake.Calls[1].Url;
            MatchCollection idMatches = Regex.Matches(detailUrl, @"ids%5B%5D=([0-9a-f-]+)");
            Check(idMatches.Count == 2, "public list details deduplicated to 2 ids: " + idMatches.Count);
        }

        static void PublicDetailsUnauthenticatedDedupCapAndSplit(string dir)
        {
            FakeMangaDex fake = new FakeMangaDex();
            // Even when signed in, public details must NEVER send a bearer token.
            MangaDexService service = SignedIn(fake, NewStore(dir));
            fake.Calls.Clear();

            // Empty or invalid ids return empty titles with zero network requests.
            Dictionary<string, object> empty = service.FetchPublicDetails(new List<string> { "", "invalid", null });
            Check(S(empty, "ok") == "True" && ((List<object>)empty["titles"]).Count == 0, "empty/invalid public details returns empty list");
            Check(fake.Calls.Count == 0, "empty public details sends no request");

            // 5000 cap + dedup + uppercase normalization.
            List<string> bigIds = new List<string>();
            bigIds.Add("bad-id");
            bigIds.Add(FakeId(0).ToUpperInvariant());
            for (int i = 0; i < 5015; i++)
            {
                bigIds.Add(FakeId(i));
            }
            int requestedIdCount = 0;
            fake.Handler = delegate(Call call)
            {
                Check(call.Method == "GET" && call.Bearer == null && call.Form == null, "public details call must have null bearerToken");
                MatchCollection matches = Regex.Matches(call.Url, @"ids%5B%5D=([0-9a-f-]+)");
                requestedIdCount += matches.Count;
                return Reply(200, "{\"data\":[]}");
            };
            Dictionary<string, object> capped = service.FetchPublicDetails(bigIds);
            Check(S(capped, "ok") == "True", "capped public details succeeds");
            Check(requestedIdCount == 5000, "public details caps deduplicated valid ids at 5000: " + requestedIdCount);
            Check(fake.Calls.Count == 50, "5000 ids fetched in 50 batches of 100: " + fake.Calls.Count);

            // 400 split fallback down to 25, all unauthenticated.
            fake.Calls.Clear();
            List<string> batch100 = new List<string>();
            for (int i = 0; i < 100; i++) batch100.Add(FakeId(i));
            string badId = FakeId(12);
            List<int> sizes = new List<int>();
            fake.Handler = delegate(Call call)
            {
                Check(call.Bearer == null, "split fallback call must have null bearerToken");
                MatchCollection matches = Regex.Matches(call.Url, @"ids%5B%5D=([0-9a-f-]+)");
                sizes.Add(matches.Count);
                if (call.Url.IndexOf("ids%5B%5D=" + badId, StringComparison.Ordinal) >= 0)
                {
                    return Reply(400, "{\"errors\":[{\"detail\":\"Bad id\"}]}");
                }
                StringBuilder data = new StringBuilder();
                for (int i = 0; i < matches.Count; i++)
                {
                    if (data.Length > 0) data.Append(',');
                    data.Append(Title(matches[i].Groups[1].Value, "T" + i, "c.jpg"));
                }
                return Reply(200, "{\"data\":[" + data + "]}");
            };
            Dictionary<string, object> splitResult = service.FetchPublicDetails(batch100);
            Check(S(splitResult, "ok") == "True", "public details succeeds after 400 split fallback");
            Check(((List<object>)splitResult["titles"]).Count == 75, "75 healthy titles returned after skipping bad 25 batch");
            Check(sizes.Count == 5 && sizes[0] == 100 && sizes[1] == 50 && sizes[2] == 25 && sizes[3] == 25 && sizes[4] == 50,
                "public details split sequence was 100 -> 50 -> 25 (skip), 25 (ok), 50 (ok)");
        }

        static string BuildSimilarNodeJson(int id, string type, bool isAdult, string english, string romaji, string nativeTitle, string description, string largeCover, string mediumCover, int avgScore, int chapters, string status, string format, string genresJson, string tagsJson, string synonymsJson)
        {
            string enPart = english != null ? "\"" + english + "\"" : "null";
            string roPart = romaji != null ? "\"" + romaji + "\"" : "null";
            string naPart = nativeTitle != null ? "\"" + nativeTitle + "\"" : "null";
            string descPart = description != null ? "\"" + description + "\"" : "null";
            string lgPart = largeCover != null ? "\"" + largeCover + "\"" : "null";
            string mdPart = mediumCover != null ? "\"" + mediumCover + "\"" : "null";
            string scorePart = avgScore > 0 ? avgScore.ToString(CultureInfo.InvariantCulture) : "0";
            string chPart = chapters > 0 ? chapters.ToString(CultureInfo.InvariantCulture) : "null";
            string statusPart = status != null ? "\"" + status + "\"" : "null";
            string formatPart = format != null ? "\"" + format + "\"" : "null";
            string gPart = genresJson != null ? genresJson : "[]";
            string tPart = tagsJson != null ? tagsJson : "[]";
            string sPart = synonymsJson != null ? synonymsJson : "[]";
            return "{\"id\":" + id.ToString(CultureInfo.InvariantCulture) +
                   ",\"type\":\"" + type + "\",\"format\":" + formatPart + ",\"status\":" + statusPart +
                   ",\"chapters\":" + chPart + ",\"averageScore\":" + scorePart +
                   ",\"isAdult\":" + (isAdult ? "true" : "false") +
                   ",\"description\":" + descPart +
                   ",\"coverImage\":{\"large\":" + lgPart + ",\"medium\":" + mdPart + "}" +
                   ",\"genres\":" + gPart + ",\"tags\":" + tPart +
                   ",\"title\":{\"english\":" + enPart + ",\"romaji\":" + roPart + ",\"native\":" + naPart + "}" +
                   ",\"synonyms\":" + sPart + "}";
        }

        static void SimilarWorksDirectIdAndSearchMatch()
        {
            List<string> bodies = new List<string>();
            SimilarWorksService svc = new SimilarWorksService(delegate(string method, string url, string body)
            {
                Check(method == "POST" && url == SimilarWorksService.AniListEndpoint, "similar lookup posts to AniList GraphQL");
                bodies.Add(body ?? "");
                if (body != null && body.IndexOf("Media(id:", StringComparison.Ordinal) >= 0)
                {
                    string relNode = BuildSimilarNodeJson(
                        101, "MANGA", false, "English Rel", "Romaji Rel", "Native Rel",
                        "A <i>great</i> story.", "https://img/l.jpg", "https://img/m.jpg",
                        86, 200, "FINISHED", "MANGA", "[\"Action\"]", "[]", "[\"Alt One\",\"Alt One\",\"Alt Two\"]");
                    string recNode = BuildSimilarNodeJson(
                        102, "MANGA", false, null, "Romaji Only", "Native Fallback",
                        "Rec synopsis.", null, "https://img/m2.jpg",
                        0, 0, "RELEASING", "ONE_SHOT", "[]", "[]", "[]");
                    string nativeNode = BuildSimilarNodeJson(
                        103, "MANGA", false, "", "  ", "Native Only",
                        null, null, null,
                        75, 12, null, null, "[]", "[]", "[]");
                    return "{\"data\":{\"Media\":{\"id\":100,\"title\":{\"english\":\"Seed\"},\"synonyms\":[]," +
                           "\"relations\":{\"edges\":[{\"relationType\":\"SEQUEL\",\"node\":" + relNode + "}]}," +
                           "\"recommendations\":{\"nodes\":[{\"rating\":10,\"mediaRecommendation\":" + recNode + "}," +
                           "{\"rating\":5,\"mediaRecommendation\":" + nativeNode + "}]}}}}";
                }
                string badMatch = BuildSimilarNodeJson(201, "MANGA", false, "Berserk of Gluttony", null, null, null, null, null, 70, 50, "RELEASING", "MANGA", "[]", "[]", "[]");
                string exactSynNode = BuildSimilarNodeJson(202, "MANGA", false, "Spy Family", "SPY\u00D7FAMILY", null, null, null, null, 85, 100, "RELEASING", "MANGA", "[]", "[]", "[\"Spy x Family Alt\"]");
                string exactRec = BuildSimilarNodeJson(203, "MANGA", false, "Matched Rec", null, null, "Cool rec", "https://img/r.jpg", null, 88, 90, "FINISHED", "MANGA", "[\"Drama\"]", "[]", "[]");
                return "{\"data\":{\"Page\":{\"media\":[" + badMatch + ",{\"id\":202,\"title\":{\"english\":\"Spy Family\",\"romaji\":\"SPY\\u00D7FAMILY\",\"native\":null},\"synonyms\":[\"Spy x Family Alt\"]," +
                       "\"relations\":{\"edges\":[]},\"recommendations\":{\"nodes\":[{\"rating\":9,\"mediaRecommendation\":" + exactRec + "}]}}]}}}";
            }, true, null);

            Dictionary<string, object> byId = svc.Lookup("Ignored Title", 100);
            Check(S(byId, "ok") == "True" && S(byId, "found") == "True", "direct ID lookup succeeds");
            Check(bodies.Count == 1 && bodies[0].IndexOf("Media(id:", StringComparison.Ordinal) >= 0, "direct ID uses Media(id:) query");
            List<object> items = (List<object>)byId["items"];
            Check(items.Count == 3, "direct ID returns 3 items: " + items.Count);

            Dictionary<string, object> i0 = (Dictionary<string, object>)items[0];
            Check(S(i0, "anilistId") == "101" && S(i0, "title") == "English Rel" &&
                  S(i0, "coverUrl") == "https://img/l.jpg" && S(i0, "averageScore") == "86" &&
                  S(i0, "chapters") == "200" && S(i0, "status") == "FINISHED" &&
                  S(i0, "format") == "MANGA" && S(i0, "relation") == "Sequel" &&
                  S(i0, "synopsis") == "A great story.", "item 0 fields parsed accurately");
            Check(((List<object>)i0["synonyms"]).Count == 2, "synonyms deduped");

            Dictionary<string, object> i1 = (Dictionary<string, object>)items[1];
            Check(S(i1, "title") == "Romaji Only" && S(i1, "coverUrl") == "https://img/m2.jpg" &&
                  i1["averageScore"] == null && i1["chapters"] == null &&
                  S(i1, "relation") == "Similar", "item 1 falls back to romaji/medium and nulls <=0 score/chapters");

            Dictionary<string, object> i2 = (Dictionary<string, object>)items[2];
            Check(S(i2, "title") == "Native Only" && i2["coverUrl"] == null &&
                  i2["status"] == null && i2["format"] == null && i2["synopsis"] == null,
                  "item 2 falls back to native and nulls missing fields");

            // Search match: exact normalized match across times symbol
            Dictionary<string, object> byTitle = svc.Lookup("Spy x Family", 0);
            Check(S(byTitle, "ok") == "True" && S(byTitle, "found") == "True", "search lookup finds SPY x FAMILY match");
            Check(((List<object>)byTitle["items"]).Count == 1, "search match returns its recommendation");

            // Search mismatch: "Berserk" must NOT match "Berserk of Gluttony"
            Dictionary<string, object> miss = svc.Lookup("Berserk", 0);
            Check(S(miss, "ok") == "True" && S(miss, "found") == "False" && ((List<object>)miss["items"]).Count == 0,
                "strict title match rejects Berserk vs Berserk of Gluttony");
        }

        static void SimilarWorksHtmlAndSynopsisCap()
        {
            string dirty = "<p>Hello <b>world</b>!<br/>Line 2 &amp; &quot;quoted&quot; &#39;single&#39;.</p>\r\n\n  Extra   spaces.";
            string cleaned = SimilarWorksService.CleanSynopsis(dirty);
            Check(cleaned == "Hello world! Line 2 & \"quoted\" 'single'. Extra spaces.", "HTML stripped, entities decoded, whitespace collapsed: " + cleaned);

            Check(SimilarWorksService.CleanSynopsis("   <br><i></i>  ") == null, "tags-only synopsis returns null");
            Check(SimilarWorksService.CleanSynopsis("") == null, "empty synopsis returns null");

            StringBuilder longText = new StringBuilder();
            for (int i = 0; i < 80; i++) longText.Append("word").Append(i).Append(' ');
            string capped = SimilarWorksService.CleanSynopsis(longText.ToString());
            Check(capped != null && capped.Length <= SimilarWorksService.MaxSynopsisChars && capped.EndsWith("...", StringComparison.Ordinal),
                "long synopsis capped <= 360 chars with ellipsis: len=" + (capped != null ? capped.Length : -1));
        }

        static void SimilarWorksFiltersAdultAndNonManga()
        {
            string seedJson = "{\"id\":500,\"relations\":{\"edges\":[" +
                "{\"relationType\":\"ADAPTATION\",\"node\":" + BuildSimilarNodeJson(501, "ANIME", false, "Anime Work", null, null, null, null, null, 80, 12, "FINISHED", "TV", "[]", "[]", "[]") + "}," +
                "{\"relationType\":\"SIDE_STORY\",\"node\":" + BuildSimilarNodeJson(502, "MANGA", true, "Adult Work", null, null, null, null, null, 80, 12, "FINISHED", "MANGA", "[]", "[]", "[]") + "}," +
                "{\"relationType\":\"SIDE_STORY\",\"node\":" + BuildSimilarNodeJson(503, "MANGA", false, "Safe Manga", null, null, null, null, null, 80, 12, "FINISHED", "MANGA", "[]", "[]", "[]") + "}" +
                "]},\"recommendations\":{\"nodes\":[" +
                "{\"rating\":5,\"mediaRecommendation\":" + BuildSimilarNodeJson(504, "MANGA", true, "Adult Rec", null, null, null, null, null, 80, 12, "FINISHED", "MANGA", "[]", "[]", "[]") + "}," +
                "{\"rating\":5,\"mediaRecommendation\":" + BuildSimilarNodeJson(505, "ANIME", false, "Anime Rec", null, null, null, null, null, 80, 12, "FINISHED", "TV", "[]", "[]", "[]") + "}" +
                "]}}";
            Dictionary<string, object> seed = Json.Deserialize<Dictionary<string, object>>(seedJson);
            List<object> items = SimilarWorksService.ExtractItemsFromSeed(seed);
            Check(items.Count == 1 && S((Dictionary<string, object>)items[0], "anilistId") == "503",
                "only type==MANGA and isAdult==false are kept: count=" + items.Count);
        }

        static void SimilarWorksTagFiltering()
        {
            Dictionary<string, object> media = Json.Deserialize<Dictionary<string, object>>(
                "{\"genres\":[\"Action\",\"Drama\"],\"tags\":[" +
                "{\"name\":\"Media Spoiler\",\"rank\":99,\"isMediaSpoiler\":true,\"isGeneralSpoiler\":false}," +
                "{\"name\":\"General Spoiler\",\"rank\":98,\"isMediaSpoiler\":false,\"isGeneralSpoiler\":true}," +
                "{\"name\":\"Low Rank\",\"rank\":54,\"isMediaSpoiler\":false,\"isGeneralSpoiler\":false}," +
                "{\"name\":\"drama\",\"rank\":90,\"isMediaSpoiler\":false,\"isGeneralSpoiler\":false}," +
                "{\"name\":\"Threshold\",\"rank\":55,\"isMediaSpoiler\":false,\"isGeneralSpoiler\":false}," +
                "{\"name\":\"Magic\",\"rank\":95,\"isMediaSpoiler\":false,\"isGeneralSpoiler\":false}," +
                "{\"name\":\"T1\",\"rank\":80,\"isMediaSpoiler\":false,\"isGeneralSpoiler\":false}," +
                "{\"name\":\"T2\",\"rank\":79,\"isMediaSpoiler\":false,\"isGeneralSpoiler\":false}," +
                "{\"name\":\"T3\",\"rank\":78,\"isMediaSpoiler\":false,\"isGeneralSpoiler\":false}," +
                "{\"name\":\"T4\",\"rank\":77,\"isMediaSpoiler\":false,\"isGeneralSpoiler\":false}," +
                "{\"name\":\"T5\",\"rank\":76,\"isMediaSpoiler\":false,\"isGeneralSpoiler\":false}" +
                "]}");
            List<string> tags = SimilarWorksService.ExtractTags(media);
            Check(tags.Count == 8, "tags capped at 8: " + tags.Count);
            Check(tags[0] == "Action" && tags[1] == "Drama" && tags[2] == "Magic" &&
                  tags[3] == "T1" && tags[7] == "T5",
                "tags keep genres first, rank desc, dedup case-insensitively: " + string.Join(",", tags.ToArray()));
            Check(!tags.Contains("Media Spoiler") && !tags.Contains("General Spoiler") && !tags.Contains("Low Rank"),
                "spoilers and rank < 55 are excluded");

            Dictionary<string, object> thresholdMedia = Json.Deserialize<Dictionary<string, object>>(
                "{\"genres\":[],\"tags\":[{\"name\":\"At 55\",\"rank\":55,\"isMediaSpoiler\":false,\"isGeneralSpoiler\":false}]}");
            List<string> thresholdTags = SimilarWorksService.ExtractTags(thresholdMedia);
            Check(thresholdTags.Count == 1 && thresholdTags[0] == "At 55", "rank == 55 is included");
        }

        static void SimilarWorksDedupSeedExclusionAndCap()
        {
            StringBuilder edges = new StringBuilder();
            edges.Append("{\"relationType\":\"PREQUEL\",\"node\":" + BuildSimilarNodeJson(900, "MANGA", false, "Seed Self", null, null, null, null, null, 80, 10, "FINISHED", "MANGA", "[]", "[]", "[]") + "},");
            edges.Append("{\"relationType\":\"SEQUEL\",\"node\":" + BuildSimilarNodeJson(901, "MANGA", false, "Dup Item", null, null, null, null, null, 80, 10, "FINISHED", "MANGA", "[]", "[]", "[]") + "},");
            edges.Append("{\"relationType\":\"SPIN_OFF\",\"node\":" + BuildSimilarNodeJson(901, "MANGA", false, "Dup Item Again", null, null, null, null, null, 80, 10, "FINISHED", "MANGA", "[]", "[]", "[]") + "}");

            StringBuilder recs = new StringBuilder();
            recs.Append("{\"rating\":20,\"mediaRecommendation\":" + BuildSimilarNodeJson(900, "MANGA", false, "Seed Rec", null, null, null, null, null, 80, 10, "FINISHED", "MANGA", "[]", "[]", "[]") + "},");
            recs.Append("{\"rating\":19,\"mediaRecommendation\":" + BuildSimilarNodeJson(901, "MANGA", false, "Dup Rec", null, null, null, null, null, 80, 10, "FINISHED", "MANGA", "[]", "[]", "[]") + "}");
            for (int i = 0; i < 20; i++)
            {
                recs.Append(",{\"rating\":10,\"mediaRecommendation\":" + BuildSimilarNodeJson(910 + i, "MANGA", false, "Rec " + i, null, null, null, null, null, 80, 10, "FINISHED", "MANGA", "[]", "[]", "[]") + "}");
            }

            Dictionary<string, object> seed = Json.Deserialize<Dictionary<string, object>>(
                "{\"id\":900,\"relations\":{\"edges\":[" + edges + "]},\"recommendations\":{\"nodes\":[" + recs + "]}}");
            List<object> items = SimilarWorksService.ExtractItemsFromSeed(seed);
            Check(items.Count == 16, "items capped at 16: " + items.Count);
            HashSet<string> ids = new HashSet<string>();
            for (int i = 0; i < items.Count; i++)
            {
                Dictionary<string, object> it = (Dictionary<string, object>)items[i];
                string id = S(it, "anilistId");
                Check(id != "900", "seed id excluded");
                Check(ids.Add(id), "no duplicate anilistId: " + id);
            }
            Dictionary<string, object> first = (Dictionary<string, object>)items[0];
            Check(S(first, "anilistId") == "901" && S(first, "relation") == "Sequel",
                "first occurrence relation (Sequel) wins over duplicate relation/recommendation");
        }

        static void SimilarWorksRelationLabels()
        {
            Check(SimilarWorksService.MapRelationLabel("PREQUEL") == "Prequel", "PREQUEL");
            Check(SimilarWorksService.MapRelationLabel("SEQUEL") == "Sequel", "SEQUEL");
            Check(SimilarWorksService.MapRelationLabel("SPIN_OFF") == "Spin-off", "SPIN_OFF");
            Check(SimilarWorksService.MapRelationLabel("SIDE_STORY") == "Side story", "SIDE_STORY");
            Check(SimilarWorksService.MapRelationLabel("ALTERNATIVE") == "Alternative", "ALTERNATIVE");
            Check(SimilarWorksService.MapRelationLabel("PARENT") == "Parent story", "PARENT");
            Check(SimilarWorksService.MapRelationLabel("SUMMARY") == "Summary", "SUMMARY");
            Check(SimilarWorksService.MapRelationLabel("CHARACTER") == "Related", "unknown maps to Related");
            Check(SimilarWorksService.MapRelationLabel("") == "Related", "empty maps to Related");
            Check(SimilarWorksService.MapRelationLabel(null) == "Related", "null maps to Related");
        }

        static void SimilarWorksCacheAndErrors()
        {
            DateTime now = new DateTime(2026, 12, 30, 12, 0, 0, DateTimeKind.Utc);
            int calls = 0;
            bool shouldThrow = false;
            SimilarWorksService svc = new SimilarWorksService(delegate(string method, string url, string body)
            {
                calls++;
                if (shouldThrow) throw new WebException("boom");
                return "{\"data\":{\"Media\":{\"id\":777,\"title\":{\"english\":\"Cached\"},\"synonyms\":[]," +
                       "\"relations\":{\"edges\":[]},\"recommendations\":{\"nodes\":[]}}}}";
            }, true, delegate() { return now; });

            Dictionary<string, object> emptyErr = svc.Lookup("   ", 0);
            Check(S(emptyErr, "ok") == "False" && S(emptyErr, "error").Length > 0, "empty input returns ok:false + error");
            Check(calls == 0, "empty input sends no request");

            // Transient error is NOT cached
            shouldThrow = true;
            Dictionary<string, object> errRes = svc.Lookup("", 777);
            Check(S(errRes, "ok") == "False" && calls == 1, "transport error returns ok:false");
            shouldThrow = false;

            Dictionary<string, object> first = svc.Lookup("", 777);
            Check(S(first, "ok") == "True" && calls == 2, "error was not cached; retry fetches");

            // Cache hit within 30 minutes
            now = now.AddMinutes(29);
            Dictionary<string, object> hit = svc.Lookup("", 777);
            Check(S(hit, "ok") == "True" && calls == 2, "cache hit within 30 minutes skips network");

            // Cache expiry at 30 minutes
            now = now.AddMinutes(1);
            Dictionary<string, object> expired = svc.Lookup("", 777);
            Check(S(expired, "ok") == "True" && calls == 3, "cache expires after 30 minutes");

            // Normalized title cache key shares entry across casing/punctuation
            int titleCalls = 0;
            SimilarWorksService titleSvc = new SimilarWorksService(delegate(string method, string url, string body)
            {
                titleCalls++;
                return "{\"data\":{\"Page\":{\"media\":[]}}}";
            }, true, delegate() { return now; });
            titleSvc.Lookup("Spy x Family!", 0);
            titleSvc.Lookup("  spy-x: family ", 0);
            Check(titleCalls == 1, "normalized title cache hit skips second request: " + titleCalls);
            titleSvc.Lookup("SPY\u00D7FAMILY", 0);
            titleSvc.Lookup(" spy\u00D7family! ", 0);
            Check(titleCalls == 2, "times-symbol normalized title cache hit skips duplicate request: " + titleCalls);

            // Bounded cache (max 100 entries) evicts oldest
            int boundCalls = 0;
            DateTime boundNow = new DateTime(2026, 12, 30, 13, 0, 0, DateTimeKind.Utc);
            SimilarWorksService boundSvc = new SimilarWorksService(delegate(string method, string url, string body)
            {
                boundCalls++;
                return "{\"data\":{\"Media\":{\"id\":1,\"title\":{\"english\":\"X\"},\"synonyms\":[]," +
                       "\"relations\":{\"edges\":[]},\"recommendations\":{\"nodes\":[]}}}}";
            }, true, delegate() { return boundNow; });
            for (int i = 1; i <= 101; i++)
            {
                boundNow = boundNow.AddSeconds(1);
                boundSvc.Lookup("", i);
            }
            Check(boundCalls == 101, "101 distinct lookups miss cache");
            boundSvc.Lookup("", 101);
            Check(boundCalls == 101, "newest entry remains cached");
            boundSvc.Lookup("", 1);
            Check(boundCalls == 102, "oldest entry evicted past 100-entry bound");
        }
    }
}
