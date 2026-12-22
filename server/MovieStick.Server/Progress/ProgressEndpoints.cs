using Microsoft.EntityFrameworkCore;
using MovieStick.Server.Auth;
using MovieStick.Server.Data;
using MovieStick.Server.Jellyfin;

namespace MovieStick.Server.Progress;

/// <summary>Position and "watched" between the app and Jellyfin (spec 3.5): per title the newer state wins, so who
/// watched on, at home on the TV or on holiday on the tablet, continues where they stopped.</summary>
internal static class ProgressEndpoints
{
    public const int MaxItems = 200;

    /// <summary>A week: longer than any film, far below an overflow of the ticks Jellyfin stores.</summary>
    public const long MaxPositionSeconds = 7 * 24 * 3600;

    /// <summary>How far a device clock may run ahead; later times are refused, so a wrong clock cannot set a mark far
    /// in the future.</summary>
    public static readonly TimeSpan MaxClockAhead = TimeSpan.FromDays(1);

    /// <summary>One sync at a time: two at once (two devices, a retry) would both add the same mark.</summary>
    private static readonly SemaphoreSlim SyncLock = new(1, 1);

    /// <summary>The app's state of a title; <c>UpdatedAt</c> is when it last changed on the device.</summary>
    public sealed record ProgressEntry(string ItemId, long PositionSeconds, bool Played, DateTimeOffset UpdatedAt);

    public sealed record SyncRequest(List<ProgressEntry> Items);

    /// <summary>The state that holds now. Source: "app" (sent to Jellyfin), "jellyfin" (newer there; the app takes
    /// it) or "same".</summary>
    public sealed record ProgressState(string ItemId, long PositionSeconds, bool Played, DateTimeOffset? UpdatedAt, string Source);

    public static void MapProgressEndpoints(this IEndpointRouteBuilder app)
    {
        var progress = app.MapGroup("/api/progress").RequireAuthorization();

        progress.MapGet("/", async (HttpContext context, JellyfinClient jellyfin, string? ids, CancellationToken ct) =>
        {
            var list = (ids ?? "").Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries).Distinct().ToList();
            if (list.Count > MaxItems || !list.All(JellyfinIds.IsValid))
                return Results.BadRequest(new ApiError("invalid_request", "Ungültige Titel."));
            var device = context.Device();
            var items = await jellyfin.GetUserDataAsync(device.Jellyfin, device.UserId, list, ct);
            return Results.Ok(items.Select(i => FromJellyfin(i, "jellyfin")).ToList());
        });

        progress.MapPost("/", async (SyncRequest body, HttpContext context, JellyfinClient jellyfin, MovieStickDb db, TimeProvider time, CancellationToken ct) =>
        {
            if (body.Items is null || body.Items.Count > MaxItems
                || !body.Items.All(i => i is not null && JellyfinIds.IsValid(i.ItemId) && i.PositionSeconds is >= 0 and <= MaxPositionSeconds && i.UpdatedAt != default))
                return Results.BadRequest(new ApiError("invalid_request", "Ungültige Titel."));
            var device = context.Device();
            var now = time.GetUtcNow();
            if (body.Items.Any(i => i.UpdatedAt > now + MaxClockAhead))
                return Results.BadRequest(new ApiError("clock_ahead", "Die Uhr des Geräts geht vor. Bitte Datum und Uhrzeit prüfen."));
            await SyncLock.WaitAsync(ct);
            try
            {
                // The last change per title, if the app sends one twice.
                var entries = body.Items.GroupBy(i => i.ItemId).Select(g => g.MaxBy(i => i.UpdatedAt)!).ToList();
                var itemIds = entries.Select(e => e.ItemId).ToList();
                var synced = await db.SyncedProgress
                    .Where(s => s.JellyfinUserId == device.UserId && s.DeviceId == device.Device.Id && itemIds.Contains(s.ItemId))
                    .ToDictionaryAsync(s => s.ItemId, ct);
                var current = (await jellyfin.GetUserDataAsync(device.Jellyfin, device.UserId, entries.Select(e => e.ItemId).ToList(), ct))
                    .ToDictionary(i => i.Id);

                var result = new List<ProgressState>();
                foreach (var entry in entries)
                {
                    // A title the account cannot see (any more): nothing to sync, the app keeps its own state.
                    if (!current.TryGetValue(entry.ItemId, out var item)) continue;
                    var data = item.UserData;
                    var jellyfinTime = data?.LastPlayedDate;
                    // News from the app only if newer than what it sent before (else Jellyfin's state holds, also when
                    // Jellyfin cleared its date, e.g. "mark as unwatched"), and newer than Jellyfin's last playback.
                    // "News" is decided on the device's own time (as stored); against Jellyfin and in Jellyfin it counts as at
                    // most now, so a clock that runs ahead does not win against everything that happens until then.
                    var known = synced.GetValueOrDefault(entry.ItemId);
                    var appHasNews = known is null || entry.UpdatedAt > known.UpdatedAt;
                    if (known is null)
                        db.SyncedProgress.Add(new SyncedProgress { JellyfinUserId = device.UserId, DeviceId = device.Device.Id, ItemId = entry.ItemId, UpdatedAt = entry.UpdatedAt });
                    else if (appHasNews)
                        known.UpdatedAt = entry.UpdatedAt;
                    var effective = entry.UpdatedAt > now ? now : entry.UpdatedAt;
                    // Watched means "from the start next time", as in Jellyfin.
                    var position = entry.Played ? 0 : entry.PositionSeconds;

                    if (!appHasNews || (jellyfinTime is not null && jellyfinTime >= effective))
                    {
                        data ??= new UserItemData(false, 0, null);
                        var same = data!.Played == entry.Played && TicksToSeconds(data.PlaybackPositionTicks) == position;
                        result.Add(FromJellyfin(item, same ? "same" : "jellyfin"));
                        continue;
                    }
                    await jellyfin.UpdateUserDataAsync(device.Jellyfin, device.UserId, entry.ItemId,
                        position * TimeSpan.TicksPerSecond, entry.Played, effective, ct);
                    result.Add(new ProgressState(entry.ItemId, position, entry.Played, effective, "app"));
                }
                await db.SaveChangesAsync(ct);
                return Results.Ok(result);
            }
            finally
            {
                SyncLock.Release();
            }
        });
    }

    private static ProgressState FromJellyfin(BaseItem item, string source) => new(
        item.Id,
        TicksToSeconds(item.UserData?.PlaybackPositionTicks ?? 0),
        item.UserData?.Played ?? false,
        item.UserData?.LastPlayedDate,
        source);

    private static long TicksToSeconds(long ticks) => ticks / TimeSpan.TicksPerSecond;
}
