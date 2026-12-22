using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Options;
using MovieStick.Server.Data;

namespace MovieStick.Server.Jobs;

/// <summary>Keeps the transcoded files under the cache limit (spec 4.3): removes files no device still waits for,
/// least recently used first. Files of open jobs are never removed.</summary>
public sealed class CacheCleaner(MovieStickDb db, IOptions<MovieStickOptions> options, ILogger<CacheCleaner> logger)
{
    public string FilesDirectory => Path.Combine(options.Value.Cache.Path, "files");

    public async Task EvictAsync(CancellationToken ct)
    {
        var limit = (long)(options.Value.Cache.MaxGigabytes * 1_000_000_000);
        var ready = await db.Variants.Where(v => v.State == VariantState.Ready)
            .Select(v => new { v.Id, v.SizeBytes, v.LastUsedAt, Open = v.Jobs.Any(j => j.State == JobState.Active) })
            .ToListAsync(ct);
        var total = ready.Sum(v => v.SizeBytes ?? 0);
        if (total <= limit) return;

        foreach (var candidate in ready.Where(v => !v.Open).OrderBy(v => v.LastUsedAt))
        {
            if (total <= limit) break;
            var variant = await db.Variants.FindAsync([candidate.Id], ct);
            if (variant is null) continue;
            DeleteFile(variant);
            db.Variants.Remove(variant);
            await db.SaveChangesAsync(ct);
            total -= candidate.SizeBytes ?? 0;
            logger.LogInformation("Removed {Title} ({Quality}) from the cache", variant.Title, variant.Quality);
        }
        if (total > limit)
            logger.LogWarning("Cache holds {Gigabytes:0.0} GB of files devices still wait for, above the limit", total / 1e9);
    }

    public static void DeleteFile(Variant variant)
    {
        if (variant.FilePath is { } path && File.Exists(path)) File.Delete(path);
    }
}
