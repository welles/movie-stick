namespace MovieStick.Server.Data;

public enum VariantState { Queued, Transcoding, Ready, Failed }

/// <summary>A transcoded file of one Jellyfin item in one quality and language setting (spec 4.2). Shared by every
/// device that chose the same; kept in the cache until it is evicted.</summary>
public sealed class Variant
{
    public required string Id { get; set; }
    public required string ItemId { get; set; }
    public required string Quality { get; set; }
    public required string Languages { get; set; }
    public int ProfileVersion { get; set; }

    public VariantState State { get; set; }
    public string? Error { get; set; }

    /// <summary>Snapshot taken when it was first chosen: the worker needs no Jellyfin session.</summary>
    public required string SourcePath { get; set; }
    public required string Title { get; set; }
    public string? OriginalLanguage { get; set; }
    public double RuntimeSeconds { get; set; }
    public long EstimatedBytes { get; set; }
    /// <summary>Metadata for the stick's item.json (<see cref="Jobs.ItemMetadata"/> as JSON).</summary>
    public required string MetadataJson { get; set; }

    public string? FilePath { get; set; }
    public long? SizeBytes { get; set; }
    public string? Sha256 { get; set; }
    /// <summary>The tracks in the file (<see cref="Jobs.FileTracks"/> as JSON).</summary>
    public string? TracksJson { get; set; }

    public DateTimeOffset CreatedAt { get; set; }
    public DateTimeOffset? ReadyAt { get; set; }
    public DateTimeOffset LastUsedAt { get; set; }

    public List<Job> Jobs { get; set; } = [];
}
