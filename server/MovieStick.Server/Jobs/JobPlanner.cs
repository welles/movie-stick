using MovieStick.Server.Jellyfin;
using MovieStick.Server.Media;

namespace MovieStick.Server.Jobs;

/// <summary>Turns a choice in the app into the files it means (spec 3.2): a movie, the episodes of a season, the
/// movies of a collection.</summary>
public sealed class JobPlanner(JellyfinClient jellyfin)
{
    public sealed record Plan(List<BaseItem> Items, string? CollectionId, string? CollectionName);

    /// <summary>Null if the item does not exist for this account; throws <see cref="ArgumentException"/> for an item
    /// that cannot be chosen as a whole (a series: seasons are chosen one by one).</summary>
    public async Task<Plan?> ExpandAsync(JellyfinDevice device, string userId, string itemId, CancellationToken ct)
    {
        var item = await jellyfin.GetItemWithMediaAsync(device, userId, itemId, ct);
        if (item is null) return null;
        var plan = item.Type switch
        {
            "Movie" or "Episode" => new Plan([item], null, null),
            "Season" when item.SeriesId is not null => new Plan(
                (await jellyfin.GetSeasonEpisodesWithMediaAsync(device, userId, item.SeriesId, item.Id, ct)).Items, null, null),
            // Series in a collection are skipped: their seasons are chosen at the series (spec 4.1).
            "BoxSet" => new Plan(
                (await jellyfin.GetChildrenWithMediaAsync(device, userId, item.Id, ct)).Items.Where(i => i.Type == "Movie").ToList(),
                item.Id, item.Name),
            _ => throw new ArgumentException("Eine Serie wird staffelweise ausgewählt."),
        };
        return plan with { Items = plan.Items.Where(i => !string.IsNullOrEmpty(i.Path)).ToList() };
    }

    /// <summary>Expected size from Jellyfin's view of the tracks; the real selection happens on the file.</summary>
    public static long Estimate(BaseItem item, QualityProfile profile, LanguageMode mode)
    {
        var seconds = (item.RunTimeTicks ?? 0) / (double)TimeSpan.TicksPerSecond;
        var audioTracks = 1;
        if (item.MediaStreams is { Count: > 0 } streams)
        {
            var media = new MediaInfo(seconds, 0, streams.Select(ToMediaStream).ToList());
            if (media.MainVideo is not null)
                audioTracks = TrackSelection.Select(media, mode, item.OriginalLanguage).Audio.Count;
        }
        return QualityProfiles.EstimateBytes(profile, seconds, audioTracks);
    }

    private static MediaStream ToMediaStream(JellyfinMediaStream s) => new(
        s.Index, s.Type.ToLowerInvariant(), s.Codec?.ToLowerInvariant() ?? "", s.Language, s.Title, s.IsDefault, s.IsForced,
        s.IsHearingImpaired, AttachedPicture: false, Channels: s.Channels);
}
