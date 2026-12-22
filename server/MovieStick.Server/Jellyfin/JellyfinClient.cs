using System.Net;
using System.Net.Http.Json;
using System.Text.Json;

namespace MovieStick.Server.Jellyfin;

/// <summary>The device a request to Jellyfin is made for: Jellyfin lists it under its devices.</summary>
public sealed record JellyfinDevice(string DeviceId, string DeviceName, string? Token = null);

/// <summary>Jellyfin's HTTP API as the service uses it. Every call is made as a device, with that device's token
/// (except the logins), so Jellyfin applies the user's library access and parental ratings itself.</summary>
public sealed class JellyfinClient(HttpClient http)
{
    public const string ClientName = "Movie Stick";

    internal static readonly JsonSerializerOptions Json = new(JsonSerializerDefaults.Web);

    /// <summary>Request bodies with Jellyfin's own property names (PascalCase).</summary>
    private static readonly JsonSerializerOptions RequestJson = new();

    private const string ListFields = "ProductionYear,OriginalTitle,DateCreated,PremiereDate,ChildCount,RecursiveItemCount";
    private const string DetailFields = ListFields + ",Overview,Genres,OriginalLanguage";
    /// <summary>Details plus what transcoding needs: the file and its tracks.</summary>
    private const string MediaFields = DetailFields + ",Path,MediaStreams";

    // ---- Login ----

    /// <summary>Returns null for wrong credentials.</summary>
    public async Task<AuthenticationResult?> AuthenticateByNameAsync(JellyfinDevice device, string username, string password, CancellationToken ct)
    {
        using var request = Request(HttpMethod.Post, "Users/AuthenticateByName", device);
        request.Content = JsonContent.Create(new { Username = username, Pw = password }, options: RequestJson);
        using var response = await SendAsync(request, ct, unauthorizedIsError: false);
        if (response.StatusCode is HttpStatusCode.Unauthorized or HttpStatusCode.Forbidden) return null;
        return await ReadAsync<AuthenticationResult>(response, ct);
    }

    /// <summary>Returns null when Quick Connect is switched off in Jellyfin.</summary>
    public async Task<QuickConnectResult?> InitiateQuickConnectAsync(JellyfinDevice device, CancellationToken ct)
    {
        using var request = Request(HttpMethod.Post, "QuickConnect/Initiate", device);
        using var response = await SendAsync(request, ct, unauthorizedIsError: false);
        if (response.StatusCode is HttpStatusCode.Unauthorized or HttpStatusCode.Forbidden) return null;
        return await ReadAsync<QuickConnectResult>(response, ct);
    }

    /// <summary>State of a Quick Connect request; null when Jellyfin no longer knows it (expired).</summary>
    public async Task<QuickConnectResult?> GetQuickConnectStateAsync(JellyfinDevice device, string secret, CancellationToken ct)
    {
        using var request = Request(HttpMethod.Get, $"QuickConnect/Connect?secret={Uri.EscapeDataString(secret)}", device);
        using var response = await SendAsync(request, ct, unauthorizedIsError: false);
        if (response.StatusCode is HttpStatusCode.NotFound or HttpStatusCode.Unauthorized or HttpStatusCode.Forbidden) return null;
        return await ReadAsync<QuickConnectResult>(response, ct);
    }

    public async Task<AuthenticationResult?> AuthenticateWithQuickConnectAsync(JellyfinDevice device, string secret, CancellationToken ct)
    {
        using var request = Request(HttpMethod.Post, "Users/AuthenticateWithQuickConnect", device);
        request.Content = JsonContent.Create(new { Secret = secret }, options: RequestJson);
        using var response = await SendAsync(request, ct, unauthorizedIsError: false);
        if (response.StatusCode is HttpStatusCode.Unauthorized or HttpStatusCode.Forbidden or HttpStatusCode.NotFound) return null;
        return await ReadAsync<AuthenticationResult>(response, ct);
    }

    /// <summary>Ends the device's session in Jellyfin; best effort.</summary>
    public async Task LogoutAsync(JellyfinDevice device, CancellationToken ct)
    {
        using var request = Request(HttpMethod.Post, "Sessions/Logout", device);
        try
        {
            using var _ = await http.SendAsync(request, ct);
        }
        catch (Exception e) when (e is HttpRequestException || (e is TaskCanceledException && !ct.IsCancellationRequested))
        {
        }
    }

    // ---- Library ----

    public Task<ItemsResult> GetItemsAsync(JellyfinDevice device, string userId, ItemQuery query, CancellationToken ct)
    {
        var parameters = new List<string>
        {
            $"userId={userId}",
            $"Fields={ListFields}",
            "EnableUserData=true",
            "EnableImageTypes=Primary",
            "ImageTypeLimit=1",
        };
        if (query.IncludeItemTypes is { } types) parameters.Add($"IncludeItemTypes={types}");
        if (query.ParentId is { } parent) parameters.Add($"ParentId={parent}");
        if (query.Recursive) parameters.Add("Recursive=true");
        if (!string.IsNullOrWhiteSpace(query.SearchTerm)) parameters.Add($"SearchTerm={Uri.EscapeDataString(query.SearchTerm.Trim())}");
        parameters.Add($"SortBy={query.SortBy}");
        parameters.Add($"SortOrder={query.SortOrder}");
        if (query.StartIndex is { } start) parameters.Add($"StartIndex={start}");
        if (query.Limit is { } limit) parameters.Add($"Limit={limit}");
        return GetAsync<ItemsResult>(device, "Items?" + string.Join('&', parameters), ct);
    }

    /// <summary>One item with details; null if it does not exist or the user may not see it.</summary>
    public async Task<BaseItem?> GetItemAsync(JellyfinDevice device, string userId, string itemId, CancellationToken ct)
    {
        var result = await GetAsync<ItemsResult>(device,
            $"Items?userId={userId}&Ids={itemId}&Fields={DetailFields}&EnableUserData=true", ct);
        return result.Items.FirstOrDefault();
    }

    public Task<ItemsResult> GetSeasonsAsync(JellyfinDevice device, string userId, string seriesId, CancellationToken ct) =>
        GetAsync<ItemsResult>(device, $"Shows/{seriesId}/Seasons?userId={userId}&Fields=ChildCount&EnableUserData=true&IsMissing=false", ct);

    public Task<ItemsResult> GetEpisodesAsync(JellyfinDevice device, string userId, string seriesId, CancellationToken ct) =>
        GetAsync<ItemsResult>(device, $"Shows/{seriesId}/Episodes?userId={userId}&EnableUserData=true&IsMissing=false", ct);

    /// <summary>The episodes of a season with file and tracks, in order.</summary>
    public Task<ItemsResult> GetSeasonEpisodesWithMediaAsync(JellyfinDevice device, string userId, string seriesId, string seasonId, CancellationToken ct) =>
        GetAsync<ItemsResult>(device, $"Shows/{seriesId}/Episodes?userId={userId}&seasonId={seasonId}&IsMissing=false&Fields={MediaFields}", ct);

    /// <summary>Items with file and tracks: one by id, or the children of a collection in release order.</summary>
    public async Task<BaseItem?> GetItemWithMediaAsync(JellyfinDevice device, string userId, string itemId, CancellationToken ct) =>
        (await GetAsync<ItemsResult>(device, $"Items?userId={userId}&Ids={itemId}&Fields={MediaFields}", ct)).Items.FirstOrDefault();

    public Task<ItemsResult> GetChildrenWithMediaAsync(JellyfinDevice device, string userId, string parentId, CancellationToken ct) =>
        GetAsync<ItemsResult>(device, $"Items?userId={userId}&ParentId={parentId}&SortBy=PremiereDate,ProductionYear,SortName&Fields={MediaFields}", ct);

    /// <summary>An image as JPEG, scaled by Jellyfin; null if the item has no such image.</summary>
    public async Task<byte[]?> GetImageAsync(JellyfinDevice device, string itemId, string imageType, int maxWidth, string? tag, CancellationToken ct)
    {
        var path = $"Items/{itemId}/Images/{imageType}?maxWidth={maxWidth}&quality=85&format=Jpg";
        if (tag is not null) path += $"&tag={Uri.EscapeDataString(tag)}";
        using var request = Request(HttpMethod.Get, path, device);
        using var response = await SendAsync(request, ct, unauthorizedIsError: true);
        if (response.StatusCode == HttpStatusCode.NotFound) return null;
        EnsureSuccess(response);
        // Stored as an immutable JPEG: anything else (e.g. a proxy's HTML page) must not end up there.
        if (response.Content.Headers.ContentType?.MediaType?.StartsWith("image/", StringComparison.OrdinalIgnoreCase) != true)
            throw new JellyfinUnavailableException($"Jellyfin answered an image request with {response.Content.Headers.ContentType?.MediaType ?? "no content type"}.");
        return await ReadBodyAsync(() => response.Content.ReadAsByteArrayAsync(ct), ct);
    }

    // ---- Progress ----

    /// <summary>Position and "played" of several items for the user (missing ones: not visible to the account).</summary>
    public async Task<List<BaseItem>> GetUserDataAsync(JellyfinDevice device, string userId, IReadOnlyCollection<string> itemIds, CancellationToken ct) =>
        itemIds.Count == 0 ? [] : (await GetAsync<ItemsResult>(device,
            $"Items?userId={userId}&Ids={string.Join(',', itemIds)}&EnableUserData=true&EnableImages=false", ct)).Items;

    public async Task UpdateUserDataAsync(JellyfinDevice device, string userId, string itemId, long positionTicks, bool played, DateTimeOffset lastPlayed, CancellationToken ct)
    {
        using var request = Request(HttpMethod.Post, $"UserItems/{itemId}/UserData?userId={userId}", device);
        request.Content = JsonContent.Create(new
        {
            PlaybackPositionTicks = positionTicks,
            Played = played,
            LastPlayedDate = lastPlayed.UtcDateTime,
        }, options: RequestJson);
        using var response = await SendAsync(request, ct, unauthorizedIsError: true);
        EnsureSuccess(response);
    }

    // ---- Plumbing ----

    private async Task<T> GetAsync<T>(JellyfinDevice device, string path, CancellationToken ct)
    {
        using var request = Request(HttpMethod.Get, path, device);
        using var response = await SendAsync(request, ct, unauthorizedIsError: true);
        return await ReadAsync<T>(response, ct);
    }

    private static HttpRequestMessage Request(HttpMethod method, string path, JellyfinDevice device)
    {
        var request = new HttpRequestMessage(method, path);
        request.Headers.TryAddWithoutValidation("Authorization", AuthorizationHeader(device));
        return request;
    }

    /// <summary>Jellyfin's client header; values are URL-encoded, as Jellyfin decodes them.</summary>
    internal static string AuthorizationHeader(JellyfinDevice device)
    {
        static string Encode(string value) => Uri.EscapeDataString(value);
        var header = $"MediaBrowser Client=\"{Encode(ClientName)}\", Device=\"{Encode(device.DeviceName)}\", " +
                     $"DeviceId=\"{Encode(device.DeviceId)}\", Version=\"{Encode(BuildInfo.Commit)}\"";
        if (device.Token is not null) header += $", Token=\"{Encode(device.Token)}\"";
        return header;
    }

    private async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken ct, bool unauthorizedIsError)
    {
        HttpResponseMessage response;
        try
        {
            response = await http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, ct);
        }
        catch (HttpRequestException e)
        {
            throw new JellyfinUnavailableException($"Jellyfin is not reachable: {e.Message}", e);
        }
        catch (TaskCanceledException e) when (!ct.IsCancellationRequested)
        {
            throw new JellyfinUnavailableException("Jellyfin did not answer in time.", e);
        }

        // 401: token revoked; 403: the account may no longer use Jellyfin (e.g. disabled). Either way the device has to log in again.
        if (unauthorizedIsError && response.StatusCode is HttpStatusCode.Unauthorized or HttpStatusCode.Forbidden)
        {
            response.Dispose();
            throw new JellyfinUnauthorizedException();
        }
        if ((int)response.StatusCode >= 500)
        {
            var status = response.StatusCode;
            response.Dispose();
            throw new JellyfinUnavailableException($"Jellyfin answered {(int)status}.");
        }
        return response;
    }

    private static void EnsureSuccess(HttpResponseMessage response)
    {
        if (!response.IsSuccessStatusCode)
            throw new JellyfinUnavailableException($"Jellyfin answered {(int)response.StatusCode} to {response.RequestMessage?.RequestUri?.AbsolutePath}.");
    }

    private static async Task<T> ReadAsync<T>(HttpResponseMessage response, CancellationToken ct)
    {
        EnsureSuccess(response);
        return await ReadBodyAsync(() => response.Content.ReadFromJsonAsync<T>(Json, ct), ct)
               ?? throw new JellyfinUnavailableException("Jellyfin answered with an empty body.");
    }

    /// <summary>Reads a response body; a dropped connection or a body that is no JSON (e.g. a proxy's error page)
    /// counts as Jellyfin being unavailable.</summary>
    private static async Task<T> ReadBodyAsync<T>(Func<Task<T>> read, CancellationToken ct)
    {
        try
        {
            return await read();
        }
        catch (Exception e) when (e is HttpRequestException or IOException or System.Text.Json.JsonException
                                      || (e is TaskCanceledException && !ct.IsCancellationRequested))
        {
            throw new JellyfinUnavailableException($"Jellyfin's answer could not be read: {e.Message}", e);
        }
    }
}

/// <summary>A query of <c>/Items</c>.</summary>
public sealed record ItemQuery
{
    public string? IncludeItemTypes { get; init; }
    public string? ParentId { get; init; }
    public bool Recursive { get; init; }
    public string? SearchTerm { get; init; }
    public string SortBy { get; init; } = "SortName";
    /// <summary>One order per key of <see cref="SortBy"/>, e.g. "Descending,Ascending" (newest first, then A–Z).</summary>
    public string SortOrder { get; init; } = "Ascending";
    public int? StartIndex { get; init; }
    public int? Limit { get; init; }
}
