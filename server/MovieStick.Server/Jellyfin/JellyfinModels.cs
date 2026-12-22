using System.Text.Json.Serialization;

namespace MovieStick.Server.Jellyfin;

// The parts of Jellyfin's API models (12.4) the service reads; property names as in Jellyfin's JSON.

public sealed record JellyfinUser(string Id, string Name);

public sealed record AuthenticationResult(JellyfinUser User, string AccessToken);

public sealed record QuickConnectResult(bool Authenticated, string Secret, string Code);

public sealed record ItemsResult(List<BaseItem> Items, int TotalRecordCount);

public sealed record UserItemData(
    bool Played,
    long PlaybackPositionTicks,
    int? UnplayedItemCount)
{
    public DateTimeOffset? LastPlayedDate { get; init; }
}

/// <summary>A track as Jellyfin knows it (from its own ffprobe run); Index is the stream index in the file.</summary>
public sealed record JellyfinMediaStream(int Index, string Type)
{
    public string? Codec { get; init; }
    public string? Language { get; init; }
    public string? Title { get; init; }
    public bool IsDefault { get; init; }
    public bool IsForced { get; init; }
    public bool IsHearingImpaired { get; init; }
    public int? Channels { get; init; }
}

public sealed record BaseItem(
    string Id,
    string Name,
    string Type)
{
    public string? OriginalTitle { get; init; }
    public string? Overview { get; init; }
    public int? ProductionYear { get; init; }
    public DateTimeOffset? PremiereDate { get; init; }
    public DateTimeOffset? DateCreated { get; init; }
    public long? RunTimeTicks { get; init; }
    public string? OfficialRating { get; init; }
    public double? CommunityRating { get; init; }
    public string? OriginalLanguage { get; init; }
    public List<string>? Genres { get; init; }
    public int? ChildCount { get; init; }
    public int? RecursiveItemCount { get; init; }
    public int? IndexNumber { get; init; }
    public int? ParentIndexNumber { get; init; }
    public string? SeriesId { get; init; }
    public string? SeriesName { get; init; }
    public string? SeasonId { get; init; }
    public string? SeasonName { get; init; }
    public string? Path { get; init; }
    public List<JellyfinMediaStream>? MediaStreams { get; init; }
    public Dictionary<string, string>? ImageTags { get; init; }
    public List<string>? BackdropImageTags { get; init; }
    public UserItemData? UserData { get; init; }

    [JsonIgnore]
    public string? PrimaryImageTag => ImageTags?.GetValueOrDefault("Primary");
}
