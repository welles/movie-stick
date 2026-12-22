using MovieStick.Server.Jellyfin;
using MovieStick.Server.Media;

namespace MovieStick.Server.Jobs;

/// <summary>What the app shows offline about a file (stick's item.json), taken from Jellyfin when it was chosen.</summary>
public sealed record ItemMetadata(
    string JellyfinId,
    string Type,
    string Name,
    string? OriginalTitle,
    int? Year,
    string? Overview,
    double RuntimeSeconds,
    string? OriginalLanguage,
    string? ImageTag,
    string? SeriesId,
    string? SeriesName,
    string? SeasonId,
    string? SeasonName,
    int? SeasonNumber,
    int? EpisodeNumber)
{
    public static ItemMetadata From(BaseItem item) => new(
        item.Id,
        Library.LibraryItem.TypeName(item.Type),
        item.Name,
        item.OriginalTitle,
        item.ProductionYear,
        item.Overview,
        (item.RunTimeTicks ?? 0) / (double)TimeSpan.TicksPerSecond,
        item.OriginalLanguage,
        item.PrimaryImageTag,
        item.SeriesId,
        item.SeriesName,
        item.SeasonId,
        item.SeasonName,
        item.Type == "Episode" ? item.ParentIndexNumber : null,
        item.Type == "Episode" ? item.IndexNumber : null);

    /// <summary>Name for logs and ffmpeg's title tag: "Serie – S01E02 – Folge" or the movie's name.</summary>
    public string DisplayTitle => SeriesName is not null && SeasonNumber is not null && EpisodeNumber is not null
        ? $"{SeriesName} – S{SeasonNumber:00}E{EpisodeNumber:00} – {Name}"
        : Name;
}

public sealed record FileTrack(string? Language, string Title, bool Default, bool Forced);

public sealed record FileTracks(List<FileTrack> Audio, List<FileTrack> Subtitles)
{
    public static FileTracks From(TrackSelection selection) => new(
        selection.Audio.Select(t => new FileTrack(t.Language, t.Title, t.Default, t.Forced)).ToList(),
        selection.Subtitles.Select(t => new FileTrack(t.Language, t.Title, t.Default, t.Forced)).ToList());
}

/// <summary>A job as the app sees it. State: "queued", "transcoding", "ready", "failed" or "downloaded".</summary>
public sealed record JobInfo(
    string Id,
    string ItemId,
    string SourceItemId,
    string Type,
    string Name,
    string? SeriesName,
    int? SeasonNumber,
    int? EpisodeNumber,
    string State,
    double? Progress,
    long Bytes,
    bool BytesAreEstimate,
    string? VariantId,
    string Quality,
    string Languages,
    string? Error,
    DateTimeOffset CreatedAt);

/// <summary>The stick's item.json (spec 5).</summary>
public sealed record StickItem(
    int FormatVersion,
    ItemMetadata Item,
    List<StickCollection> Collections,
    string Quality,
    string Languages,
    int ProfileVersion,
    long SizeBytes,
    string Sha256,
    FileTracks Tracks,
    DateTimeOffset CreatedAt);

public sealed record StickCollection(string Id, string Name);

public sealed record CreateJobsRequest(string ItemId, string Quality, string Languages);

public sealed record CreateJobsResponse(List<JobInfo> Created, int Skipped, long EstimatedBytes);

/// <summary>For "Ganze Sammlung/Staffel auf den Stick": how many files, how many already there, how large.</summary>
public sealed record Estimate(int Count, int AlreadyOnDevice, long EstimatedBytes);
