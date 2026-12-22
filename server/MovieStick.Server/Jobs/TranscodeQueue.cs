using System.Collections.Concurrent;
using Microsoft.EntityFrameworkCore;
using MovieStick.Server.Data;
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
        await RecoverAsync(stoppingToken);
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

    /// <summary>After a restart: what was transcoding starts over, half-written files go.</summary>
    private async Task RecoverAsync(CancellationToken ct)
    {
        using var scope = scopes.CreateScope();
        var db = scope.ServiceProvider.GetRequiredService<MovieStickDb>();
        await db.Variants.Where(v => v.State == VariantState.Transcoding)
            .ExecuteUpdateAsync(v => v.SetProperty(x => x.State, VariantState.Queued), ct);
        var files = scope.ServiceProvider.GetRequiredService<CacheCleaner>().FilesDirectory;
        if (Directory.Exists(files))
            foreach (var part in Directory.EnumerateFiles(files, "*.part")) File.Delete(part);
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

        var variant = await db.Variants.FindAsync([variantId], stoppingToken);
        if (variant is null) return;
        variant.State = VariantState.Transcoding;
        variant.Error = null;
        await db.SaveChangesAsync(stoppingToken);

        using var cancel = CancellationTokenSource.CreateLinkedTokenSource(stoppingToken);
        lock (runningLock) running = (variantId, cancel);
        progress[variantId] = 0;
        var output = Path.Combine(cleaner.FilesDirectory, $"{variantId}.mkv");
        logger.LogInformation("Transcoding {Title} ({Quality}, {Languages})", variant.Title, variant.Quality, variant.Languages);
        try
        {
            var result = await transcoder.TranscodeAsync(
                new TranscodeRequest(variant.SourcePath, output, QualityProfiles.Find(variant.Quality)!,
                    LanguageModes.Parse(variant.Languages)!.Value, variant.OriginalLanguage, variant.Title),
                new Progress<double>(value => progress[variantId] = value), cancel.Token);

            variant.State = VariantState.Ready;
            variant.FilePath = output;
            variant.SizeBytes = result.SizeBytes;
            variant.Sha256 = result.Sha256;
            variant.TracksJson = System.Text.Json.JsonSerializer.Serialize(FileTracks.From(result.Tracks), Json);
            variant.ReadyAt = variant.LastUsedAt = time.GetUtcNow();
            await db.SaveChangesAsync(CancellationToken.None);
            logger.LogInformation("Ready: {Title}, {Megabytes:0} MB{Copied}{Capped}", variant.Title, result.SizeBytes / 1e6,
                result.CopiedVideo ? ", video copied" : "", result.Capped ? ", capped" : "");
            await cleaner.EvictAsync(CancellationToken.None);
        }
        catch (OperationCanceledException) when (stoppingToken.IsCancellationRequested)
        {
            // Shutdown: starts over after the restart.
            await db.Variants.Where(v => v.Id == variantId)
                .ExecuteUpdateAsync(v => v.SetProperty(x => x.State, VariantState.Queued), CancellationToken.None);
            throw;
        }
        catch (OperationCanceledException)
        {
            // Nobody wants it any more; the job endpoint has removed it.
            logger.LogInformation("Stopped transcoding {Title}", variant.Title);
        }
        catch (Exception e) when (e is MediaException or IOException or InvalidOperationException)
        {
            logger.LogWarning("Transcoding {Title} failed: {Message}", variant.Title, e.Message);
            await db.Variants.Where(v => v.Id == variantId).ExecuteUpdateAsync(v => v
                .SetProperty(x => x.State, VariantState.Failed)
                .SetProperty(x => x.Error, e.Message.Length > 2000 ? e.Message[..2000] : e.Message), CancellationToken.None);
        }
        finally
        {
            lock (runningLock) running = null;
            progress.TryRemove(variantId, out _);
        }
    }

    internal static readonly System.Text.Json.JsonSerializerOptions Json = new(System.Text.Json.JsonSerializerDefaults.Web);
}
