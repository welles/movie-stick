using System.Text.Json;
using Microsoft.EntityFrameworkCore;
using MovieStick.Server.Auth;
using MovieStick.Server.Data;
using MovieStick.Server.Jellyfin;
using MovieStick.Server.Media;

namespace MovieStick.Server.Jobs;

/// <summary>Choosing files for the stick, following their state and downloading them (spec 3.2, 4.3, 4.4).</summary>
internal static class JobEndpoints
{
    private static readonly JsonSerializerOptions Json = TranscodeQueue.Json;

    public static void MapJobEndpoints(this IEndpointRouteBuilder app)
    {
        var jobs = app.MapGroup("/api/jobs").RequireAuthorization();

        jobs.MapGet("/estimate", async (HttpContext context, JobPlanner planner, MovieStickDb db, string itemId, string quality, string languages, CancellationToken ct) =>
        {
            if (!JellyfinIds.IsValid(itemId)) return NotFound();
            if (Parse(quality, languages) is not ({ } profile, { } mode)) return InvalidSetting();
            var device = context.Device();
            JobPlanner.Plan? plan;
            try { plan = await planner.ExpandAsync(device.Jellyfin, device.UserId, itemId, ct); }
            catch (ArgumentException e) { return Results.BadRequest(new ApiError("invalid_request", e.Message)); }
            if (plan is null) return NotFound();

            var present = await ItemsOnDeviceAsync(db, device.Device.Id, plan.Items.Select(i => i.Id).ToList(), ct);
            var missing = plan.Items.Where(i => !present.Contains(i.Id)).ToList();
            return Results.Ok(new Estimate(plan.Items.Count, plan.Items.Count - missing.Count,
                missing.Sum(i => JobPlanner.Estimate(i, profile, mode))));
        });

        jobs.MapPost("/", async (CreateJobsRequest body, HttpContext context, JobPlanner planner, MovieStickDb db, TranscodeQueue queue, TimeProvider time, CancellationToken ct) =>
        {
            if (!JellyfinIds.IsValid(body.ItemId)) return NotFound();
            if (Parse(body.Quality, body.Languages) is not ({ } profile, { } mode)) return InvalidSetting();
            var device = context.Device();
            // Jellyfin first, outside the lock: a slow Jellyfin must not hold up downloads, cancels and the queue.
            JobPlanner.Plan? plan;
            try { plan = await planner.ExpandAsync(device.Jellyfin, device.UserId, body.ItemId, ct); }
            catch (ArgumentException e) { return Results.BadRequest(new ApiError("invalid_request", e.Message)); }
            if (plan is null) return NotFound();
            return await JobLock.RunAsync(() => CreateJobsAsync(body, plan, profile, mode, device, db, queue, time, ct), ct);
        });

        jobs.MapGet("/", async (HttpContext context, MovieStickDb db, TranscodeQueue queue, CancellationToken ct) =>
        {
            var list = await db.Jobs.Include(j => j.Variant)
                .Where(j => j.DeviceId == context.Device().Device.Id)
                .OrderBy(j => j.Sequence)
                .ToListAsync(ct);
            return Results.Ok(list.Select(j => ToInfo(j, queue)).ToList());
        });

        jobs.MapDelete("/{id}", async (string id, HttpContext context, MovieStickDb db, TranscodeQueue queue, CancellationToken ct) =>
        {
            await JobLock.Semaphore.WaitAsync(ct);
            try
            {
                var job = await db.Jobs.SingleOrDefaultAsync(j => j.Id == id && j.DeviceId == context.Device().Device.Id, ct);
                if (job is null) return NotFound();
                db.Jobs.Remove(job);
                await db.SaveChangesAsync(ct);

                // A file nobody waits for any more is not made; a finished one stays in the cache. Decided in the
                // database (the worker may finish it meanwhile), and ffmpeg is stopped only once that is saved.
                await queue.DropUnwantedAsync(db);
                return Results.NoContent();
            }
            finally
            {
                JobLock.Semaphore.Release();
            }
        });

        jobs.MapPost("/{id}/retry", (string id, HttpContext context, MovieStickDb db, TranscodeQueue queue, CancellationToken ct) => LockedAsync(async () =>
        {
            var job = await db.Jobs.Include(j => j.Variant)
                .SingleOrDefaultAsync(j => j.Id == id && j.DeviceId == context.Device().Device.Id, ct);
            if (job?.Variant is null) return NotFound();
            if (job.Variant.State == VariantState.Failed)
            {
                job.Variant.State = VariantState.Queued;
                job.Variant.Error = null;
            }
            await db.SaveChangesAsync(ct);
            await WaitAgainIfGoneAsync(db, queue, job.Variant, job.DeviceId, ct);
            queue.Signal();
            return Results.Ok(ToInfo(job, queue));
        }, ct));

        jobs.MapPost("/{id}/downloaded", async (string id, HttpContext context, MovieStickDb db, TimeProvider time, TranscodeQueue queue, CancellationToken ct) =>
        {
            var job = await db.Jobs.Include(j => j.Variant)
                .SingleOrDefaultAsync(j => j.Id == id && j.DeviceId == context.Device().Device.Id, ct);
            if (job is null) return NotFound();
            if (job.State != JobState.Downloaded)
            {
                if (job.Variant?.State != VariantState.Ready)
                    return Results.Conflict(new ApiError("not_ready", "Die Datei ist noch nicht fertig."));
                job.State = JobState.Downloaded;
                job.DownloadedAt = job.Variant.LastUsedAt = time.GetUtcNow();
                await db.SaveChangesAsync(ct);
            }
            return Results.Ok(ToInfo(job, queue));
        });

        // The app deleted titles from the stick: their files may leave the cache, and they can be chosen again.
        app.MapPost("/api/stick/removed", async (RemovedRequest body, HttpContext context, MovieStickDb db, TranscodeQueue queue, CancellationToken ct) =>
        {
            if (body.ItemIds is null) return Results.BadRequest(new ApiError("invalid_request", "itemIds fehlt."));
            var deviceId = context.Device().Device.Id;
            return await JobLock.RunAsync(async () =>
            {
                var removed = await db.Jobs
                    .Where(j => j.DeviceId == deviceId && j.State == JobState.Downloaded && body.ItemIds.Contains(j.ItemId))
                    .ExecuteDeleteAsync(ct);
                // An evicted file (variant without file) nobody refers to any more goes with them.
                await queue.DropUnwantedAsync(db);
                return Results.Ok(new { removed });
            }, ct);
        }).RequireAuthorization();

        var variants = app.MapGroup("/api/variants").RequireAuthorization();

        variants.MapGet("/{id}/file", (string id, HttpContext context, MovieStickDb db, TimeProvider time, TranscodeQueue queue, CancellationToken ct) => LockedAsync(async () =>
        {
            var variant = await VariantOfDeviceAsync(db, context, id, ct);
            if (variant is null) return NotFound();
            if (await WaitAgainIfGoneAsync(db, queue, variant, context.Device().Device.Id, ct))
                return Results.Conflict(new ApiError("not_ready", "Die Datei ist noch nicht fertig."));
            if (variant is not { State: VariantState.Ready, FilePath: { } path })
                return Results.Conflict(new ApiError("not_ready", "Die Datei ist noch nicht fertig."));
            await db.Variants.Where(v => v.Id == id).ExecuteUpdateAsync(v => v.SetProperty(x => x.LastUsedAt, time.GetUtcNow()), ct);
            // Opened while the lock is held: an eviction right after cannot pull the file away (an open file stays
            // readable on Linux until it is closed). Range requests let the app resume a download (spec 3.2).
            FileStream stream;
            try
            {
                stream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read | FileShare.Delete, 1 << 16, useAsync: true);
            }
            catch (FileNotFoundException)
            {
                return Results.Conflict(new ApiError("not_ready", "Die Datei ist noch nicht fertig."));
            }
            return Results.Stream(stream, "video/x-matroska", enableRangeProcessing: true);
        }, ct));

        variants.MapGet("/{id}/item", async (string id, HttpContext context, MovieStickDb db, CancellationToken ct) =>
        {
            var variant = await VariantOfDeviceAsync(db, context, id, ct);
            if (variant is not { State: VariantState.Ready }) return NotFound();
            var collections = await db.Jobs
                .Where(j => j.DeviceId == context.Device().Device.Id && j.VariantId == id && j.CollectionId != null)
                .Select(j => new StickCollection(j.CollectionId!, j.CollectionName ?? ""))
                .Distinct()
                .ToListAsync(ct);
            return Results.Ok(new StickItem(
                1,
                JsonSerializer.Deserialize<ItemMetadata>(variant.MetadataJson, Json)!,
                collections,
                variant.Quality,
                variant.Languages,
                variant.ProfileVersion,
                variant.SizeBytes ?? 0,
                variant.Sha256 ?? "",
                JsonSerializer.Deserialize<FileTracks>(variant.TracksJson ?? "{}", Json) ?? new FileTracks([], []),
                variant.ReadyAt ?? variant.CreatedAt));
        });
    }

    private static async Task<IResult> CreateJobsAsync(CreateJobsRequest body, JobPlanner.Plan plan, QualityProfile profile, LanguageMode mode,
        CurrentDevice device, MovieStickDb db, TranscodeQueue queue, TimeProvider time, CancellationToken ct)
    {
        var present = await ItemsOnDeviceAsync(db, device.Device.Id, plan.Items.Select(i => i.Id).ToList(), ct);
        var sequence = (await db.Jobs.MaxAsync(j => (long?)j.Sequence, ct) ?? 0) + 1;
        var now = time.GetUtcNow();
        var created = new List<Job>();
        long estimated = 0;
        foreach (var item in plan.Items.Where(i => !present.Contains(i.Id)))
        {
            var estimate = JobPlanner.Estimate(item, profile, mode);
            var variant = await db.Variants.SingleOrDefaultAsync(v => v.ItemId == item.Id && v.Quality == profile.Key
                && v.Languages == mode.Key() && v.ProfileVersion == QualityProfiles.Version, ct);
            if (variant is not null)
            {
                CacheCleaner.RepairIfFileMissing(variant);
                if (variant.State is VariantState.Queued or VariantState.Failed)
                {
                    // To be made (again): from the item as Jellyfin has it now (the file may have been replaced).
                    var fresh = ItemMetadata.From(item);
                    variant.SourcePath = item.Path!;
                    variant.Title = fresh.DisplayTitle;
                    variant.OriginalLanguage = item.OriginalLanguage;
                    variant.RuntimeSeconds = fresh.RuntimeSeconds;
                    variant.EstimatedBytes = estimate;
                    variant.MetadataJson = JsonSerializer.Serialize(fresh, Json);
                    variant.State = VariantState.Queued;
                    variant.Error = null;
                }
            }
            if (variant is null)
            {
                var metadata = ItemMetadata.From(item);
                variant = new Variant
                {
                    Id = Guid.NewGuid().ToString("N"),
                    ItemId = item.Id,
                    Quality = profile.Key,
                    Languages = mode.Key(),
                    ProfileVersion = QualityProfiles.Version,
                    State = VariantState.Queued,
                    SourcePath = item.Path!,
                    Title = metadata.DisplayTitle,
                    OriginalLanguage = item.OriginalLanguage,
                    RuntimeSeconds = metadata.RuntimeSeconds,
                    EstimatedBytes = estimate,
                    MetadataJson = JsonSerializer.Serialize(metadata, Json),
                    CreatedAt = now,
                    LastUsedAt = now,
                };
                db.Variants.Add(variant);
            }
            var job = new Job
            {
                Id = Guid.NewGuid().ToString("N"),
                DeviceId = device.Device.Id,
                ItemId = item.Id,
                VariantId = variant.Id,
                Variant = variant,
                SourceItemId = body.ItemId,
                CollectionId = plan.CollectionId,
                CollectionName = plan.CollectionName,
                State = JobState.Active,
                Sequence = sequence++,
                CreatedAt = now,
            };
            db.Jobs.Add(job);
            created.Add(job);
            estimated += variant.State == VariantState.Ready ? variant.SizeBytes ?? estimate : estimate;
        }
        await db.SaveChangesAsync(ct);
        queue.Signal();
        return Results.Ok(new CreateJobsResponse(created.Select(j => ToInfo(j, queue)).ToList(), plan.Items.Count - created.Count, estimated));
    }

    /// <summary>The file is not there (lost, or evicted from the cache): it is made again, and the device's downloaded
    /// job waits for it again, so the queue picks it up. True if it has to be made.</summary>
    private static async Task<bool> WaitAgainIfGoneAsync(MovieStickDb db, TranscodeQueue queue, Variant variant, string deviceId, CancellationToken ct)
    {
        CacheCleaner.RepairIfFileMissing(variant);
        if (variant.State == VariantState.Ready) return false;
        foreach (var own in await db.Jobs.Where(j => j.VariantId == variant.Id && j.DeviceId == deviceId && j.State == JobState.Downloaded).ToListAsync(ct))
            own.State = JobState.Active;
        await db.SaveChangesAsync(ct);
        queue.Signal();
        return true;
    }

    /// <summary>Runs a handler that changes a variant's state under <see cref="JobLock"/>.</summary>
    private static async Task<IResult> LockedAsync(Func<Task<IResult>> handler, CancellationToken ct)
    {
        await JobLock.Semaphore.WaitAsync(ct);
        try
        {
            return await handler();
        }
        finally
        {
            JobLock.Semaphore.Release();
        }
    }

    public sealed record RemovedRequest(List<string> ItemIds);

    /// <summary>A device gets a file only if it has a job for it.</summary>
    private static Task<Variant?> VariantOfDeviceAsync(MovieStickDb db, HttpContext context, string id, CancellationToken ct) =>
        db.Variants.SingleOrDefaultAsync(v => v.Id == id && v.Jobs.Any(j => j.DeviceId == context.Device().Device.Id), ct);

    /// <summary>Items the device already has or waits for (any quality): chosen again, they are skipped.</summary>
    private static async Task<HashSet<string>> ItemsOnDeviceAsync(MovieStickDb db, string deviceId, List<string> itemIds, CancellationToken ct) =>
        (await db.Jobs.Where(j => j.DeviceId == deviceId && itemIds.Contains(j.ItemId)).Select(j => j.ItemId).ToListAsync(ct)).ToHashSet();

    private static (QualityProfile?, LanguageMode?) Parse(string? quality, string? languages) =>
        (QualityProfiles.Find(quality), LanguageModes.Parse(languages));

    internal static JobInfo ToInfo(Job job, TranscodeQueue queue)
    {
        var variant = job.Variant;
        var metadata = variant is null ? null : JsonSerializer.Deserialize<ItemMetadata>(variant.MetadataJson, Json);
        var state = job.State == JobState.Downloaded ? "downloaded" : variant?.State switch
        {
            VariantState.Queued => "queued",
            VariantState.Transcoding => "transcoding",
            VariantState.Ready => "ready",
            _ => "failed",
        };
        double? progress = state switch
        {
            "transcoding" => queue.ProgressOf(variant!.Id) ?? 0,
            "ready" or "downloaded" => 1,
            _ => null,
        };
        return new JobInfo(
            job.Id, job.ItemId, job.SourceItemId,
            metadata?.Type ?? "movie", metadata?.Name ?? "", metadata?.SeriesName, metadata?.SeasonNumber, metadata?.EpisodeNumber,
            state, progress,
            variant?.SizeBytes ?? variant?.EstimatedBytes ?? 0, variant?.SizeBytes is null,
            variant?.Id, variant?.Quality ?? "", variant?.Languages ?? "", variant?.Error, job.CreatedAt);
    }

    private static IResult InvalidSetting() =>
        Results.BadRequest(new ApiError("invalid_request", "Qualität oder Sprachen sind ungültig."));

    private static IResult NotFound() => Results.NotFound(new ApiError("not_found", "Nicht gefunden."));
}
