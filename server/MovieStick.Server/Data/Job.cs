namespace MovieStick.Server.Data;

public enum JobState { Active, Downloaded }

/// <summary>One file a device wants on its stick (spec 4.3). Cancelled jobs are deleted.</summary>
public sealed class Job
{
    public required string Id { get; set; }
    public required string DeviceId { get; set; }
    public Device? Device { get; set; }
    public required string ItemId { get; set; }

    /// <summary>The variant; it stays, without file, when its file is evicted from the cache.</summary>
    public string? VariantId { get; set; }
    public Variant? Variant { get; set; }

    /// <summary>What was chosen in the app: the movie, season or collection.</summary>
    public required string SourceItemId { get; set; }
    /// <summary>The collection the movie was chosen from, for the stick's item.json.</summary>
    public string? CollectionId { get; set; }
    public string? CollectionName { get; set; }

    public JobState State { get; set; }
    /// <summary>Order of selection; the queue serves each device in this order.</summary>
    public long Sequence { get; set; }
    public DateTimeOffset CreatedAt { get; set; }
    public DateTimeOffset? DownloadedAt { get; set; }
}
