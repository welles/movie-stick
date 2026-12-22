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

    private static readonly TimeSpan ClockTolerance = TimeSpan.FromMinutes(5);

    /// <summary>Older times are garbage (a device clock reset to 1970, a missing value).</summary>
    private static readonly DateTimeOffset EarliestTime = new(2020, 1, 1, 0, 0, 0, TimeSpan.Zero);

    /// <summary>One sync per device at a time: two at once (a retry) would both add the same mark. Other devices are
    /// not held up.</summary>
    private static readonly System.Collections.Concurrent.ConcurrentDictionary<string, SemaphoreSlim> SyncLocks = new();

    /// <summary>The app's state of a title; <c>UpdatedAt</c> is when it last changed on the device.</summary>
    public sealed record ProgressEntry(string ItemId, long PositionSeconds, bool Played, DateTimeOffset UpdatedAt);

    public sealed record SyncRequest(List<ProgressEntry> Items);

    /// <summary>The state that holds now. Source: "app" (sent to Jellyfin), "jellyfin" (newer there; the app takes
    /// it) or "same".</summary>
    public sealed record ProgressState(string ItemId, long PositionSeconds, bool Played, DateTimeOffset? UpdatedAt, string Source);

    public static void MapProgressEndpoints(this IEndpointRouteBuilder app)
    {
        var progress = app.MapGroup("/api/progress").RequireAuthorization();

        progress.MapGet("/", async (HttpContext context, JellyfinClient jellyfin, MovieStickDb db, TimeProvider time, string? ids, CancellationToken ct) =>
        {
            var list = (ids ?? "").Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries).Distinct().ToList();
            if (list.Count > MaxItems || !list.All(JellyfinIds.IsValid))
                return Results.BadRequest(new ApiError("invalid_request", "Ungültige Titel."));
            var device = context.Device();
            var items = await jellyfin.GetUserDataAsync(device.Jellyfin, device.UserId, list, ct);
            // The app takes these states: their times are known from now on (see POST).
            var now = time.GetUtcNow();
            var syncLock = SyncLocks.GetOrAdd(device.Device.Id, _ => new SemaphoreSlim(1, 1));
            await syncLock.WaitAsync(ct);
            try
            {
                var itemIds = items.Select(i => i.Id).ToList();
                var synced = await db.SyncedProgress
                    .Where(s => s.JellyfinUserId == device.UserId && s.DeviceId == device.Device.Id && itemIds.Contains(s.ItemId))
                    .ToDictionaryAsync(s => s.ItemId, ct);
                foreach (var item in items)
                    if (item.UserData?.LastPlayedDate is { } played)
                        Mark(db, synced, device.UserId, device.Device.Id, item.Id, played, played > now ? now : played);
                await db.SaveChangesAsync(ct);
            }
            finally
            {
                syncLock.Release();
            }
            return Results.Ok(items.Select(i => FromJellyfin(i, "jellyfin")).ToList());
        });

        progress.MapPost("/", async (SyncRequest body, HttpContext context, JellyfinClient jellyfin, MovieStickDb db, TimeProvider time, CancellationToken ct) =>
        {
            if (body.Items is null || body.Items.Count > MaxItems
                || !body.Items.All(i => i is not null && JellyfinIds.IsValid(i.ItemId) && i.PositionSeconds is >= 0 and <= MaxPositionSeconds && i.UpdatedAt >= EarliestTime))
                return Results.BadRequest(new ApiError("invalid_request", "Ungültige Titel."));
            var device = context.Device();
            var now = time.GetUtcNow();
            var syncLock = SyncLocks.GetOrAdd(device.Device.Id, _ => new SemaphoreSlim(1, 1));
            await syncLock.WaitAsync(ct);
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
                    // Against Jellyfin and in Jellyfin a time counts as at most now: a clock that runs ahead does not win
                    // against everything that happens until then.
                    var effective = entry.UpdatedAt > now ? now : entry.UpdatedAt;
                    // News from the app only if it is not the state it sent before (same device time) and newer than the
                    // mark; else Jellyfin's state holds, also when Jellyfin cleared its date ("mark as unwatched").
                    var known = synced.GetValueOrDefault(entry.ItemId);
                    // A little tolerance: after a sync with a clock that ran ahead the mark is the server's time, and a
                    // corrected device clock may be slightly behind it.
                    var appHasNews = known is null || (entry.UpdatedAt != known.SentAt && effective > known.UpdatedAt - ClockTolerance);
                    // The app's state as it is (spec 3.5): it sets "watched" and position 0 at the end of a title, keeps
                    // "watched" with a position while watching it again (as Jellyfin does), and clears "watched" only
                    // when someone marks the title as unwatched.
                    var position = entry.PositionSeconds;

                    if (!appHasNews || (jellyfinTime is not null && jellyfinTime >= effective))
                    {
                        // Remembered as known: the time the app gets back with Jellyfin's state (it takes that state and
                        // may send it again), or else its own time. Sent back later, it is no news, so it cannot undo
                        // "mark as unwatched" in between.
                        if (jellyfinTime is { } adopted) Mark(db, synced, device.UserId, device.Device.Id, entry.ItemId, adopted, adopted > now ? now : adopted);
                        else if (appHasNews) Mark(db, synced, device.UserId, device.Device.Id, entry.ItemId, entry.UpdatedAt, effective);
                        await db.SaveChangesAsync(ct);
                        data ??= new UserItemData(false, 0, null);
                        var same = data!.Played == entry.Played && TicksToSeconds(data.PlaybackPositionTicks) == position;
                        result.Add(FromJellyfin(item, same ? "same" : "jellyfin"));
                        continue;
                    }
                    await jellyfin.UpdateUserDataAsync(device.Jellyfin, device.UserId, entry.ItemId,
                        position * TimeSpan.TicksPerSecond, entry.Played, effective, ct);
                    // Saved per title right after Jellyfin took it: a later failure does not lose the marks of the earlier ones.
                    Mark(db, synced, device.UserId, device.Device.Id, entry.ItemId, entry.UpdatedAt, effective);
                    await db.SaveChangesAsync(CancellationToken.None);
                    result.Add(new ProgressState(entry.ItemId, position, entry.Played, effective, "app"));
                }
                return Results.Ok(result);
            }
            finally
            {
                syncLock.Release();
            }
        });
    }

    /// <summary>Notes a time of a title as known for this installation: <paramref name="sent"/> exactly as the app
    /// has it (to recognise it when sent again), <paramref name="at"/> capped to now (the mark news must pass).</summary>
    private static void Mark(MovieStickDb db, Dictionary<string, SyncedProgress> synced, string userId, string deviceId, string itemId,
        DateTimeOffset sent, DateTimeOffset at)
    {
        if (synced.GetValueOrDefault(itemId) is { } mark)
        {
            mark.SentAt = sent;
            if (at > mark.UpdatedAt) mark.UpdatedAt = at;
            return;
        }
        mark = new SyncedProgress { JellyfinUserId = userId, DeviceId = deviceId, ItemId = itemId, UpdatedAt = at, SentAt = sent };
        db.SyncedProgress.Add(mark);
        synced[itemId] = mark;
    }

    private static ProgressState FromJellyfin(BaseItem item, string source) => new(
        item.Id,
        TicksToSeconds(item.UserData?.PlaybackPositionTicks ?? 0),
        item.UserData?.Played ?? false,
        item.UserData?.LastPlayedDate,
        source);

    private static long TicksToSeconds(long ticks) => ticks / TimeSpan.TicksPerSecond;
}
