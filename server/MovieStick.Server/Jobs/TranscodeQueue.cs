using System.Collections.Concurrent;
using Microsoft.EntityFrameworkCore;
using MovieStick.Server.Data;
using MovieStick.Server.Jellyfin;
using MovieStick.Server.Media;

namespace MovieStick.Server.Jobs;

/// <summary>Transcodes one file at a time (the GPU is shared with Jellyfin), taking turns between the devices that
/// wait (spec 4.3), each device in the order of its selection.</summary>
public sealed class TranscodeQueue(IServiceScopeFactory scopes, TimeProvider time, ILogger<TranscodeQueue> logger) : BackgroundService
{
    private readonly SemaphoreSlim signal = new(0);
    private readonly ConcurrentDictionary<string, double> progress = new();
    private readonly Dictionary<string, DateTimeOffset> lastServed = [];
    private (string VariantId, CancellationTokenSource Cancel)? running;
    private readonly Lock runningLock = new();

    /// <summary>Something new to do.</summary>
    public void Signal()
    {
        if (signal.CurrentCount == 0) signal.Release();
    }

    public double? ProgressOf(string variantId) => progress.TryGetValue(variantId, out var value) ? value : null;

    /// <summary>After jobs went away (cancel, logout, account change): drops files that were not made yet and that no
    /// job points to, and stops the running transcode if no device waits for it any more.</summary>
    public async Task DropUnwantedAsync(MovieStickDb db)
    {
        await db.Variants.Where(v => v.State != VariantState.Ready && !v.Jobs.Any()).ExecuteDeleteAsync(CancellationToken.None);
        string? current;
        lock (runningLock) current = running?.VariantId;
        if (current is not null && !await db.Jobs.AnyAsync(j => j.VariantId == current && j.State == JobState.Active))
            CancelIfRunning(current);
    }

    /// <summary>Stops the running transcode of a file nobody wants any more.</summary>
    public void CancelIfRunning(string variantId)
    {
        lock (runningLock)
            if (running is { } current && current.VariantId == variantId) current.Cancel.Cancel();
    }

    /// <summary>For tests: until nothing is queued or transcoding.</summary>
    public async Task WaitUntilIdleAsync(TimeSpan timeout)
    {
        var until = DateTime.UtcNow + timeout;
        while (DateTime.UtcNow < until)
        {
            using var scope = scopes.CreateScope();
            var db = scope.ServiceProvider.GetRequiredService<MovieStickDb>();
            if (!await db.Variants.AnyAsync(v => (v.State == VariantState.Queued && v.Jobs.Any(j => j.State == JobState.Active))
                                                 || v.State == VariantState.Transcoding))
                return;
            await Task.Delay(100);
        }
        throw new TimeoutException("The queue did not become idle.");
    }

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        try
        {
            await RecoverAsync(stoppingToken);
        }
        catch (Exception e) when (e is not OperationCanceledException)
        {
            // A file that cannot be cleaned up must not keep the server from starting.
            logger.LogError(e, "Recovering the queue after the start failed");
        }
        while (!stoppingToken.IsCancellationRequested)
        {
            try
            {
                var next = await PickAsync(stoppingToken);
                if (next is null)
                {
                    await signal.WaitAsync(TimeSpan.FromSeconds(30), stoppingToken);
                    continue;
                }
                await RunAsync(next, stoppingToken);
            }
            catch (OperationCanceledException) when (stoppingToken.IsCancellationRequested)
            {
                break;
            }
            catch (Exception e)
            {
                logger.LogError(e, "Queue error");
                await Task.Delay(TimeSpan.FromSeconds(10), stoppingToken);
            }
        }
    }

    /// <summary>After a restart: what was transcoding starts over, half-written and orphaned files go, and files
    /// that vanished from the cache (it may be wiped) are made again for whoever still wants them.</summary>
    private async Task RecoverAsync(CancellationToken ct)
    {
        using var scope = scopes.CreateScope();
        var db = scope.ServiceProvider.GetRequiredService<MovieStickDb>();
        var cleaner = scope.ServiceProvider.GetRequiredService<CacheCleaner>();
        await db.Variants.Where(v => v.State == VariantState.Transcoding)
            .ExecuteUpdateAsync(v => v.SetProperty(x => x.State, VariantState.Queued), ct);

        foreach (var variant in await db.Variants.Where(v => v.State == VariantState.Ready).ToListAsync(ct))
            if (variant.FilePath is null || !File.Exists(variant.FilePath))
            {
                logger.LogWarning("The file of {Title} is missing from the cache; it is made again when needed", variant.Title);
                CacheCleaner.ForgetFile(variant);
            }
        await db.SaveChangesAsync(ct);

        if (!Directory.Exists(cleaner.FilesDirectory)) return;
        var known = (await db.Variants.Where(v => v.FilePath != null).Select(v => v.FilePath!).ToListAsync(ct)).ToHashSet();
        foreach (var file in Directory.EnumerateFiles(cleaner.FilesDirectory))
            if (file.EndsWith(".part", StringComparison.Ordinal) || !known.Contains(file))
                File.Delete(file);
    }

    private async Task<string?> PickAsync(CancellationToken ct)
    {
        using var scope = scopes.CreateScope();
        var db = scope.ServiceProvider.GetRequiredService<MovieStickDb>();
        var waiting = await db.Jobs
            .Where(j => j.State == JobState.Active && j.Variant != null && j.Variant.State == VariantState.Queued)
            .Select(j => new { j.DeviceId, VariantId = j.VariantId!, j.Sequence })
            .ToListAsync(ct);
        var next = ChooseNext(waiting.Select(j => (j.DeviceId, j.VariantId, j.Sequence)).ToList(), lastServed);
        if (next is null) return null;
        lastServed[next.Value.DeviceId] = time.GetUtcNow();
        return next.Value.VariantId;
    }

    /// <summary>The device served longest ago goes first (ties: the earlier selection); each device in the order of
    /// its selection.</summary>
    internal static (string DeviceId, string VariantId)? ChooseNext(
        IReadOnlyList<(string DeviceId, string VariantId, long Sequence)> waiting, IReadOnlyDictionary<string, DateTimeOffset> lastServed)
    {
        if (waiting.Count == 0) return null;
        var device = waiting
            .GroupBy(j => j.DeviceId)
            .OrderBy(g => lastServed.GetValueOrDefault(g.Key, DateTimeOffset.MinValue))
            .ThenBy(g => g.Min(j => j.Sequence))
            .First();
        return (device.Key, device.OrderBy(j => j.Sequence).First().VariantId);
    }

    private async Task RunAsync(string variantId, CancellationToken stoppingToken)
    {
        using var scope = scopes.CreateScope();
        var db = scope.ServiceProvider.GetRequiredService<MovieStickDb>();
        var transcoder = scope.ServiceProvider.GetRequiredService<Transcoder>();
        var cleaner = scope.ServiceProvider.GetRequiredService<CacheCleaner>();
        var output = Path.Combine(cleaner.FilesDirectory, $"{variantId}.mkv");

        // Registered before anything else, so a cancel that arrives from now on is never missed.
        using var cancel = CancellationTokenSource.CreateLinkedTokenSource(stoppingToken);
        lock (runningLock) running = (variantId, cancel);
        progress[variantId] = 0;
        Variant? variant = null;
        try
        {
            await RefreshSourceAsync(scope.ServiceProvider, db, variantId, stoppingToken);
            // Under the job lock, and with this transcode already registered: a cancel either came before (no active
            // job any more, nothing to do) or comes after (it finds the running transcode and stops it).
            variant = await JobLock.RunAsync(async () =>
            {
                var found = await db.Variants.FindAsync([variantId], stoppingToken);
                if (found is null || !await db.Jobs.AnyAsync(j => j.VariantId == variantId && j.State == JobState.Active, stoppingToken))
                    return null;
                found.State = VariantState.Transcoding;
                found.Error = null;
                await db.SaveChangesAsync(stoppingToken);
                return found;
            }, stoppingToken);
            if (variant is null) return;
            logger.LogInformation("Transcoding {Title} ({Quality}, {Languages})", variant.Title, variant.Quality, variant.Languages);

            var profile = QualityProfiles.Find(variant.Quality) ?? throw new MediaException($"Unknown quality {variant.Quality}.");
            var languages = LanguageModes.Parse(variant.Languages) ?? throw new MediaException($"Unknown languages {variant.Languages}.");
            var result = await transcoder.TranscodeAsync(
                new TranscodeRequest(variant.SourcePath, output, profile, languages, variant.OriginalLanguage, variant.Title),
                new SynchronousProgress(value => progress[variantId] = value), cancel.Token);

            variant.State = VariantState.Ready;
            variant.FilePath = output;
            variant.SizeBytes = result.SizeBytes;
            variant.Sha256 = result.Sha256;
            variant.TracksJson = System.Text.Json.JsonSerializer.Serialize(FileTracks.From(result.Tracks), Json);
            variant.ReadyAt = variant.LastUsedAt = time.GetUtcNow();
            await db.SaveChangesAsync(CancellationToken.None);
            logger.LogInformation("Ready: {Title}, {Megabytes:0} MB{Copied}{Capped}", variant.Title, result.SizeBytes / 1e6,
                result.CopiedVideo ? ", video copied" : "", result.Capped ? ", capped" : "");
        }
        catch (OperationCanceledException) when (stoppingToken.IsCancellationRequested)
        {
            // Shutdown: starts over after the restart.
            await db.Variants.Where(v => v.Id == variantId)
                .ExecuteUpdateAsync(v => v.SetProperty(x => x.State, VariantState.Queued), CancellationToken.None);
            throw;
        }
        catch (Exception e) when (e is OperationCanceledException or DbUpdateConcurrencyException)
        {
            // Nobody wants it any more: the job endpoint has removed it, also when the cancel came just before or
            // after ffmpeg ran.
            logger.LogInformation("Stopped transcoding {Title}", variant?.Title ?? variantId);
            if (File.Exists(output)) File.Delete(output);
            // If the row is still there (the cancel was not followed by a delete), it waits again instead of
            // looking busy forever.
            await db.Variants.Where(v => v.Id == variantId && v.State == VariantState.Transcoding)
                .ExecuteUpdateAsync(v => v.SetProperty(x => x.State, VariantState.Queued), CancellationToken.None);
        }
        catch (Exception e)
        {
            // Anything else (ffmpeg missing, file not readable, …) fails the file instead of leaving it stuck; it can
            // be retried from the app.
            logger.LogWarning(e, "Transcoding {Title} failed", variant?.Title ?? variantId);
            if (File.Exists(output)) File.Delete(output);
            // The details (paths, ffmpeg's output) are in the log; the app gets a short reason.
            var reason = e is MediaException media ? media.Reason : "Das Vorbereiten ist fehlgeschlagen.";
            await db.Variants.Where(v => v.Id == variantId).ExecuteUpdateAsync(v => v
                .SetProperty(x => x.State, VariantState.Failed)
                .SetProperty(x => x.Error, reason), CancellationToken.None);
        }
        finally
        {
            lock (runningLock) running = null;
            progress.TryRemove(variantId, out _);
        }

        // Outside the transcode's error handling: a failure while removing other files must not cost this one. In a
        // fresh scope (nothing left over from a failed save) and under the job lock (a file chosen meanwhile stays).
        try
        {
            await JobLock.RunAsync(async () =>
            {
                using var evictScope = scopes.CreateScope();
                await evictScope.ServiceProvider.GetRequiredService<CacheCleaner>().EvictAsync(CancellationToken.None);
            });
        }
        catch (Exception e)
        {
            logger.LogWarning(e, "Cleaning up the cache failed");
        }
    }

    /// <summary>Path and details as Jellyfin has them now (the file may have been replaced or renamed since it was
    /// chosen), read with the session of a device that waits for it. If Jellyfin cannot tell, the stored ones stay.</summary>
    private async Task RefreshSourceAsync(IServiceProvider services, MovieStickDb db, string variantId, CancellationToken ct)
    {
        // Every waiting device in turn: one whose Jellyfin session ended does not keep the others from telling.
        var devices = await db.Jobs.Where(j => j.VariantId == variantId && j.State == JobState.Active)
            .OrderBy(j => j.Sequence)
            .Select(j => new { j.Variant!.ItemId, j.Device!.Id, j.Device.Name, j.Device.JellyfinToken, j.Device.JellyfinUserId })
            .ToListAsync(ct);
        foreach (var waiting in devices)
        {
            if (await TryRefreshAsync(services, db, variantId, waiting.ItemId, new JellyfinDevice(waiting.Id, waiting.Name, waiting.JellyfinToken), waiting.JellyfinUserId, ct))
                return;
        }
    }

    private async Task<bool> TryRefreshAsync(IServiceProvider services, MovieStickDb db, string variantId, string itemId, JellyfinDevice device, string userId, CancellationToken ct)
    {
        try
        {
            var jellyfin = services.GetRequiredService<JellyfinClient>();
            var item = await jellyfin.GetItemWithMediaAsync(device, userId, itemId, ct);
            if (item?.Path is not { Length: > 0 } path) return false;
            var metadata = ItemMetadata.From(item);
            var json = System.Text.Json.JsonSerializer.Serialize(metadata, Json);
            await db.Variants.Where(v => v.Id == variantId && v.State == VariantState.Queued).ExecuteUpdateAsync(v => v
                .SetProperty(x => x.SourcePath, path)
                .SetProperty(x => x.Title, metadata.DisplayTitle)
                .SetProperty(x => x.OriginalLanguage, item.OriginalLanguage)
                .SetProperty(x => x.RuntimeSeconds, metadata.RuntimeSeconds)
                .SetProperty(x => x.MetadataJson, json), ct);
            return true;
        }
        catch (JellyfinUnauthorizedException)
        {
            logger.LogInformation("Jellyfin no longer accepts device {Device}; trying the next one for {Variant}", device.DeviceName, variantId);
            return false;
        }
        catch (JellyfinUnavailableException e)
        {
            // Jellyfin itself is down: the others would not get an answer either; the stored path stays.
            logger.LogInformation("Jellyfin could not refresh {Variant}: {Message}; using the stored path", variantId, e.Message);
            return true;
        }
    }

    /// <summary>Reports at once, on the transcoder's thread: <see cref="Progress{T}"/> would post to the thread pool, out
    /// of order and possibly after the entry was removed.</summary>
    private sealed class SynchronousProgress(Action<double> report) : IProgress<double>
    {
        public void Report(double value) => report(value);
    }

    internal static readonly System.Text.Json.JsonSerializerOptions Json = new(System.Text.Json.JsonSerializerDefaults.Web);
}
