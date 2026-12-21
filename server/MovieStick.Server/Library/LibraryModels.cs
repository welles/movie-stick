using MovieStick.Server.Jellyfin;

namespace MovieStick.Server.Library;

// What the app gets from the catalog: flat, in seconds, with Jellyfin's ids and image tags.

public sealed record Page<T>(List<T> Items, int Total);

/// <summary>A movie, series or collection in a list. Type: "movie", "series", "collection".</summary>
public sealed record LibraryItem(
    string Id,
    string Type,
    string Name,
    int? Year,
    long? RuntimeSeconds,
    string? ImageTag,
    bool Played,
    long PlaybackPositionSeconds,
    int? ChildCount)
{
    public static LibraryItem From(BaseItem item) => new(
        item.Id,
        TypeName(item.Type),
        item.Name,
        item.ProductionYear,
        Seconds(item.RunTimeTicks),
        item.PrimaryImageTag,
        item.UserData?.Played ?? false,
        Seconds(item.UserData?.PlaybackPositionTicks) ?? 0,
        item.Type switch
        {
            "Series" => item.RecursiveItemCount,
            "BoxSet" => item.ChildCount,
            _ => null,
        });

    internal static string TypeName(string jellyfinType) => jellyfinType switch
    {
        "Movie" => "movie",
        "Series" => "series",
        "BoxSet" => "collection",
        "Season" => "season",
        "Episode" => "episode",
        _ => jellyfinType.ToLowerInvariant(),
    };

    internal static long? Seconds(long? ticks) => ticks / TimeSpan.TicksPerSecond;
}

public sealed record ItemDetails(
    string Id,
    string Type,
    string Name,
    string? OriginalTitle,
    int? Year,
    string? Overview,
    long? RuntimeSeconds,
    string? OfficialRating,
    double? CommunityRating,
    List<string> Genres,
    string? OriginalLanguage,
    string? ImageTag,
    string? BackdropTag,
    bool Played,
    long PlaybackPositionSeconds,
    int? ChildCount)
{
    public static ItemDetails From(BaseItem item)
    {
        var summary = LibraryItem.From(item);
        return new ItemDetails(
            item.Id, summary.Type, item.Name, item.OriginalTitle, item.ProductionYear, item.Overview,
            summary.RuntimeSeconds, item.OfficialRating, item.CommunityRating, item.Genres ?? [], item.OriginalLanguage,
            item.PrimaryImageTag, item.BackdropImageTags?.FirstOrDefault(), summary.Played,
            summary.PlaybackPositionSeconds, summary.ChildCount);
    }
}

/// <summary>A season with the number and total length of the episodes that exist as files.</summary>
public sealed record Season(
    string Id,
    string Name,
    int? Number,
    int EpisodeCount,
    long RuntimeSeconds,
    string? ImageTag,
    bool Played);

public sealed record CollectionDetails(ItemDetails Collection, List<LibraryItem> Items);
