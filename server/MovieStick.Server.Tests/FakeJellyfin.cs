using System.Net;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace MovieStick.Server.Tests;

/// <summary>Jellyfin for the tests: answers the calls the service makes with small, hand-made data shaped like
/// Jellyfin 12.4's answers. Tokens it has issued are valid until <see cref="Revoke"/>.</summary>
public sealed class FakeJellyfin : HttpMessageHandler
{
    public const string UserId = "f00dbabe00000000000000000000aaaa";
    public const string OtherUserId = "f00dbabe00000000000000000000bbbb";
    public const string MovieId = "11111111111111111111111111111111";
    public const string SeriesId = "22222222222222222222222222222222";
    public const string Season1Id = "33333333333333333333333333333331";
    public const string Season2Id = "33333333333333333333333333333332";
    public const string CollectionId = "44444444444444444444444444444444";
    public const string SecondMovieId = "55555555555555555555555555555555";

    private readonly HashSet<string> validTokens = [];
    private int tokenCounter;

    public List<(HttpMethod Method, string PathAndQuery, string? Authorization)> Requests { get; } = [];
    public bool QuickConnectConfirmed { get; set; }
    public bool LogoutTimesOut { get; set; }
    public bool QuickConnectDisabled { get; set; }
    /// <summary>Library calls fail as if Jellyfin were down.</summary>
    public bool Down { get; set; }
    /// <summary>Library calls answer 200 with an HTML page (a proxy in front of Jellyfin).</summary>
    public bool HtmlInsteadOfJson { get; set; }
    public bool HtmlOnlyForImages { get; set; }
    /// <summary>Tokens Jellyfin answers with 403 (account disabled).</summary>
    public HashSet<string> ForbiddenTokens { get; } = [];
    /// <summary>Items the account no longer sees.</summary>
    public HashSet<string> HiddenItems { get; } = [];
    /// <summary>Position and "played" per item as Jellyfin keeps them (set by tests or by the server's updates).</summary>
    public Dictionary<string, JsonObject> UserData { get; } = [];

    private JsonObject WithUserData(JsonObject item)
    {
        if (UserData.TryGetValue(item["Id"]!.GetValue<string>(), out var data)) item["UserData"] = data.DeepClone();
        return item;
    }
    public int ImageRequests { get; private set; }

    public void Revoke(string token) => validTokens.Remove(token);
    public IReadOnlyCollection<string> ValidTokens => validTokens;

    protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken ct)
    {
        var auth = request.Headers.TryGetValues("Authorization", out var values) ? values.Single() : null;
        var path = request.RequestUri!.AbsolutePath.TrimStart('/');
        var query = System.Web.HttpUtility.ParseQueryString(request.RequestUri.Query);
        lock (Requests) Requests.Add((request.Method, request.RequestUri.PathAndQuery, auth));

        switch (path)
        {
            case "Users/AuthenticateByName":
            {
                var body = JsonNode.Parse(await request.Content!.ReadAsStringAsync(ct))!;
                var user = body["Username"]!.GetValue<string>();
                return user is "mama" or "papa" && body["Pw"]!.GetValue<string>() == "geheim"
                    ? Json(AuthResult(user))
                    : new HttpResponseMessage(HttpStatusCode.Unauthorized);
            }
            case "QuickConnect/Initiate":
                if (QuickConnectDisabled) return new HttpResponseMessage(HttpStatusCode.Unauthorized);
                return Json(new { Authenticated = false, Secret = "qc-secret", Code = "123456" });
            case "QuickConnect/Connect":
                return query["secret"] == "qc-secret"
                    ? Json(new { Authenticated = QuickConnectConfirmed, Secret = "qc-secret", Code = "123456" })
                    : new HttpResponseMessage(HttpStatusCode.NotFound);
            case "Users/AuthenticateWithQuickConnect":
                return QuickConnectConfirmed ? Json(AuthResult()) : new HttpResponseMessage(HttpStatusCode.Unauthorized);
            case "Sessions/Logout":
                if (LogoutTimesOut) throw new TaskCanceledException("timeout");
                validTokens.Remove(TokenOf(auth) ?? "");
                return new HttpResponseMessage(HttpStatusCode.NoContent);
        }

        if (TokenOf(auth) is not { } token || !validTokens.Contains(token))
            return new HttpResponseMessage(HttpStatusCode.Unauthorized);
        if (ForbiddenTokens.Contains(token)) return new HttpResponseMessage(HttpStatusCode.Forbidden);
        if (Down) throw new HttpRequestException("Connection refused");
        if (HtmlInsteadOfJson && (path.Contains("/Images/") || !HtmlOnlyForImages))
            return new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent("<html>Bad Gateway</html>", Encoding.UTF8, "text/html") };

        if (path == "Items")
        {
            if (query["Ids"] is { } ids)
            {
                var wanted = ids.Split(',').Where(id => !HiddenItems.Contains(id)).ToHashSet();
                return Json(Result(AllItems().Where(i => wanted.Contains(i["Id"]!.GetValue<string>())).Select(WithUserData)));
            }
            if (query["ParentId"] == CollectionId) return Json(Result(AllItems().Where(i => i["Type"]!.GetValue<string>() == "Movie")));
            var type = query["IncludeItemTypes"];
            var search = query["SearchTerm"];
            var items = AllItems()
                .Where(i => i["Type"]!.GetValue<string>() == type)
                .Where(i => search is null || i["Name"]!.GetValue<string>().Contains(search, StringComparison.OrdinalIgnoreCase));
            return Json(Result(items));
        }
        if (path == $"Shows/{SeriesId}/Seasons")
            return Json(Result([
                Item(Season1Id, "Staffel 1", "Season", extra: new() { ["IndexNumber"] = 1, ["SeriesId"] = SeriesId }),
                Item(Season2Id, "Staffel 2", "Season", extra: new() { ["IndexNumber"] = 2, ["SeriesId"] = SeriesId }),
            ]));
        if (path == $"Shows/{SeriesId}/Episodes")
        {
            List<JsonObject> episodes = [Episode("e1", Season1Id, 1, 1500), Episode("e2", Season1Id, 2, 1600), Episode("e3", Season2Id, 1, 1400)];
            return Json(Result(episodes
                .Where(e => query["seasonId"] is not { } season || e["SeasonId"]!.GetValue<string>() == season)
                .Select(WithMedia)));
        }
        if (request.Method == HttpMethod.Post && path.StartsWith("UserItems/") && path.EndsWith("/UserData"))
        {
            var id = path.Split('/')[1];
            var body = JsonNode.Parse(await request.Content!.ReadAsStringAsync(ct))!.AsObject();
            UserData[id] = new JsonObject
            {
                ["Played"] = body["Played"]!.GetValue<bool>(),
                ["PlaybackPositionTicks"] = body["PlaybackPositionTicks"]!.GetValue<long>(),
                ["LastPlayedDate"] = body["LastPlayedDate"]!.GetValue<string>(),
            };
            return new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent("{}", Encoding.UTF8, "application/json") };
        }
        if (path.StartsWith("Items/") && path.Contains("/Images/"))
        {
            ImageRequests++;
            if (!path.StartsWith($"Items/{MovieId}/")) return new HttpResponseMessage(HttpStatusCode.NotFound);
            var content = new ByteArrayContent([0xFF, 0xD8, 0xFF, 0xD9]);
            content.Headers.ContentType = new("image/jpeg");
            return new HttpResponseMessage(HttpStatusCode.OK) { Content = content };
        }
        return new HttpResponseMessage(HttpStatusCode.NotFound);
    }

    private object AuthResult(string user = "mama")
    {
        var token = $"jf-token-{Interlocked.Increment(ref tokenCounter)}";
        validTokens.Add(token);
        var id = user == "mama" ? UserId : OtherUserId;
        return new { User = new { Id = id, Name = user }, AccessToken = token, ServerId = "server" };
    }

    private static string? TokenOf(string? auth)
    {
        if (auth is null) return null;
        var marker = "Token=\"";
        var start = auth.IndexOf(marker, StringComparison.Ordinal);
        if (start < 0) return null;
        start += marker.Length;
        return Uri.UnescapeDataString(auth[start..auth.IndexOf('"', start)]);
    }

    /// <summary>The file every movie and episode points to (a generated test movie); unset: no Path.</summary>
    public string? MediaPath { get; set; }
    /// <summary>An item whose file does not exist.</summary>
    public string? BrokenItemId { get; set; }

    private JsonObject WithMedia(JsonObject item)
    {
        if (MediaPath is null) return item;
        item["Path"] = item["Id"]!.GetValue<string>() == BrokenItemId ? "/nonexistent/movie.mkv" : MediaPath;
        item["RunTimeTicks"] ??= 4 * TimeSpan.TicksPerSecond;
        item["MediaStreams"] = new JsonArray(
            new JsonObject { ["Index"] = 0, ["Type"] = "Video", ["Codec"] = "h264" },
            new JsonObject { ["Index"] = 1, ["Type"] = "Audio", ["Codec"] = "aac", ["Language"] = "ger", ["Title"] = "Deutsch 5.1", ["Channels"] = 6 },
            new JsonObject { ["Index"] = 2, ["Type"] = "Audio", ["Codec"] = "aac", ["Language"] = "ger", ["Title"] = "Deutsch [Audio Description]", ["Channels"] = 2 },
            new JsonObject { ["Index"] = 3, ["Type"] = "Audio", ["Codec"] = "aac", ["Language"] = "eng", ["Title"] = "English", ["IsDefault"] = true, ["Channels"] = 2 });
        return item;
    }

    private List<JsonObject> AllItems() =>
    [
        WithMedia(Item(MovieId, "Das Boot", "Movie", extra: new()
        {
            ["OriginalTitle"] = "Das Boot", ["ProductionYear"] = 1981, ["RunTimeTicks"] = 89_640_000_000L,
            ["Overview"] = "U-96 auf Feindfahrt.", ["OriginalLanguage"] = "de", ["Genres"] = new JsonArray("Krieg", "Drama"),
            ["ImageTags"] = new JsonObject { ["Primary"] = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" },
            ["BackdropImageTags"] = new JsonArray("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"),
            ["UserData"] = new JsonObject { ["Played"] = false, ["PlaybackPositionTicks"] = 600_000_000L },
        })),
        WithMedia(Item(SecondMovieId, "Heimat", "Movie", extra: new() { ["ProductionYear"] = 1984 })),
        Item(Season1Id, "Staffel 1", "Season", extra: new() { ["IndexNumber"] = 1, ["SeriesId"] = SeriesId }),
        Item(Season2Id, "Staffel 2", "Season", extra: new() { ["IndexNumber"] = 2, ["SeriesId"] = SeriesId }),
        Item(SeriesId, "Babylon Berlin", "Series", extra: new() { ["ChildCount"] = 2, ["RecursiveItemCount"] = 3 }),
        Item(CollectionId, "Boot Filmreihe", "BoxSet", extra: new() { ["ChildCount"] = 2 }),
    ];

    private static JsonObject Item(string id, string name, string type, Dictionary<string, JsonNode?>? extra = null)
    {
        var item = new JsonObject { ["Id"] = id, ["Name"] = name, ["Type"] = type, ["ServerId"] = "server" };
        foreach (var (key, value) in extra ?? []) item[key] = value;
        item["UserData"] ??= new JsonObject { ["Played"] = false, ["PlaybackPositionTicks"] = 0 };
        return item;
    }

    private static JsonObject Episode(string id, string seasonId, int number, int seconds) =>
        Item(id.PadLeft(32, '0'), $"Folge {number}", "Episode", new()
        {
            ["SeasonId"] = seasonId, ["IndexNumber"] = number, ["RunTimeTicks"] = seconds * TimeSpan.TicksPerSecond,
            ["SeriesId"] = SeriesId, ["SeriesName"] = "Babylon Berlin", ["ParentIndexNumber"] = seasonId == Season1Id ? 1 : 2,
        });

    private static JsonObject Result(IEnumerable<JsonObject> items)
    {
        var array = new JsonArray(items.Select(i => (JsonNode)i.DeepClone()).ToArray());
        return new JsonObject { ["Items"] = array, ["TotalRecordCount"] = array.Count, ["StartIndex"] = 0 };
    }

    private static HttpResponseMessage Json(object body) => new(HttpStatusCode.OK)
    {
        Content = new StringContent(JsonSerializer.Serialize(body), Encoding.UTF8, "application/json"),
    };
}
