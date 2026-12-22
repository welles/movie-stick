using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Options;
using MovieStick.Server.Data;

namespace MovieStick.Server.Jobs;

/// <summary>Keeps the transcoded files under the cache limit (spec 4.3): removes files no device still waits for,
/// least recently used first. Files of open jobs are never removed. The variant itself stays (without file), so
/// downloaded jobs keep their names and the file can be made again if someone chooses it.</summary>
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
            ForgetFile(variant);
            await db.SaveChangesAsync(ct);
            total -= candidate.SizeBytes ?? 0;
            logger.LogInformation("Removed {Title} ({Quality}) from the cache", variant.Title, variant.Quality);
        }
        if (total > limit)
            logger.LogWarning("Cache holds {Gigabytes:0.0} GB of files devices still wait for, above the limit", total / 1e9);
    }

    /// <summary>Deletes the file (if still there) and puts the variant back to "to be made": the queue makes it
    /// again only while a device waits for it.</summary>
    public static void ForgetFile(Variant variant)
    {
        if (variant.FilePath is { } path && File.Exists(path)) File.Delete(path);
        variant.State = VariantState.Queued;
        variant.FilePath = null;
        variant.SizeBytes = null;
        variant.Sha256 = null;
        variant.TracksJson = null;
        variant.ReadyAt = null;
    }

    /// <summary>A ready variant whose file is gone (cache wiped) is made again.</summary>
    public static bool RepairIfFileMissing(Variant variant)
    {
        if (variant.State != VariantState.Ready || (variant.FilePath is { } path && File.Exists(path))) return false;
        ForgetFile(variant);
        return true;
    }
}
